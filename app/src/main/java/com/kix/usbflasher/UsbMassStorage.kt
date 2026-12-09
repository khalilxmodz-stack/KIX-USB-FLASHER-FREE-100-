package com.kix.usbflasher

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.Arrays
import kotlin.math.min

/**
 * USB Mass Storage Bulk-Only Transport (BOT) writer.
 *
 * Supports common block-storage command sets over BOT. UAS (protocol 0x62),
 * CBI transport, hubs that do not expose a standard mass-storage interface,
 * and vendor-specific transports are intentionally not treated as BOT.
 */
class UsbMassStorage private constructor(
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
    private val wireCdbLength: Int
) : Closeable {

    data class Capacity(val blockCount: Long, val blockSize: Int)

    private class ScsiCommandRejectedException(
        val opcode: Int,
        val status: Int
    ) : IOException(
        "USB drive rejected SCSI command 0x${opcode.toString(16).padStart(2, '0')} (status $status)."
    )

    private var nextTag = 1L
    private var use16ByteCommands = false
    private var cachedCapacity: Capacity? = null

    private fun ensureConnected() {
        if (manager.deviceList[device.deviceName] == null) {
            throw IOException("USB device disconnected during flashing.")
        }
    }

    fun flash(input: InputStream, imageSize: Long, onProgress: (Long, Long) -> Unit): Boolean {
        val capacity = readCapacity()
        val blocksNeeded = try {
            FlashPlanner.blocksNeeded(imageSize, capacity.blockSize, capacity.blockCount)
        } catch (error: IllegalArgumentException) {
            throw IOException(error.message ?: "The ISO does not fit on this USB drive.", error)
        }

        val maxBlocksPerTransfer = try {
            FlashPlanner.maxBlocksPerTransfer(capacity.blockSize)
        } catch (error: IllegalArgumentException) {
            throw IOException(error.message ?: "Unsupported USB sector size.", error)
        }

        // Two reusable 16 KiB buffers keep live transfer memory bounded and avoid
        // allocating fresh arrays for every chunk of a multi-gigabyte ISO.
        val expected = ByteArray(FlashPlanner.MAX_TRANSFER_BYTES)
        val actual = ByteArray(FlashPlanner.MAX_TRANSFER_BYTES)

        var currentLba = 0L
        var sourceBytesWritten = 0L

        while (currentLba < blocksNeeded) {
            ensureConnected()

            val blockCount = min(maxBlocksPerTransfer.toLong(), blocksNeeded - currentLba).toInt()
            val transferSize = FlashPlanner.transferSize(blockCount, capacity.blockSize)
            val validBytes = min(imageSize - sourceBytesWritten, transferSize.toLong()).toInt()

            readFully(input, expected, validBytes)
            Arrays.fill(expected, validBytes, expected.size, 0.toByte())
            Arrays.fill(actual, 0.toByte())

            execute(writeCommand(currentLba, blockCount), dataOut = expected, dataOutLength = transferSize)
            execute(
                readCommand(currentLba, blockCount),
                dataIn = actual,
                dataInLength = transferSize
            )

            if (!NativeVerifier.sameBytes(expected, actual)) {
                throw IOException(
                    "Read-back verification failed near USB block $currentLba. " +
                        "The drive may be faulty or unstable."
                )
            }

            sourceBytesWritten += validBytes.toLong()
            currentLba += blockCount.toLong()
            // Keep progress below 100% until the final cache-sync step has completed.
            val reserved = maxOf(1L, imageSize / 100L)
            val dataPhaseLimit = (imageSize - reserved).coerceAtLeast(0L)
            onProgress(min(sourceBytesWritten, dataPhaseLimit), imageSize)
        }

        if (input.read() != -1) {
            throw IOException("The ISO file changed while it was being flashed.")
        }

        ensureConnected()
        val cacheSyncSupported = synchronizeCache()
        onProgress(imageSize, imageSize)
        return cacheSyncSupported
    }

    fun readCapacity(): Capacity {
        ensureConnected()
        val response = execute(
            byteArrayOf(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            dataIn = ByteArray(8),
            dataInLength = 8
        ) ?: throw IOException("USB drive did not return its capacity.")

        if (response.size < 8) throw IOException("Invalid READ CAPACITY response.")

        val lastLba32 = readUInt32BigEndian(response, 0)
        val blockSize = readUInt32BigEndian(response, 4)
        val lastLba: Long

        if (lastLba32 == 0xFFFFFFFFL) {
            if (wireCdbLength < 16) {
                throw IOException("This USB device reports a capacity that requires 16-byte SCSI commands.")
            }
            val capacity16 = execute(
                readCapacity16Command(),
                dataIn = ByteArray(32),
                dataInLength = 32
            ) ?: throw IOException("USB drive did not return its extended capacity.")
            lastLba = readUInt64BigEndian(capacity16, 0)
            if (lastLba < 0L || lastLba == Long.MAX_VALUE) {
                throw IOException("USB drive capacity is too large for this Android device.")
            }
            use16ByteCommands = true
        } else {
            lastLba = lastLba32
            use16ByteCommands = false
        }

        if (blockSize <= 0L || blockSize > Int.MAX_VALUE) {
            throw IOException("USB drive reported an invalid sector size.")
        }
        return Capacity(lastLba + 1L, blockSize.toInt()).also { cachedCapacity = it }
    }

    /** Writes one aligned chunk (maximum 16 KiB) to the given logical block address. */
    fun writeBlocks(lba: Long, data: ByteArray) {
        ensureConnected()
        val capacity = cachedCapacity ?: readCapacity()
        if (lba < 0L || data.isEmpty() || data.size % capacity.blockSize != 0) {
            throw IOException("USB write must contain whole logical sectors.")
        }
        if (data.size > FlashPlanner.MAX_TRANSFER_BYTES) {
            throw IOException("USB format write exceeds the 16 KiB transfer limit.")
        }
        val blocks = data.size / capacity.blockSize
        if (lba > capacity.blockCount - blocks.toLong()) {
            throw IOException("USB format write would exceed the end of the drive.")
        }
        execute(writeCommand(lba, blocks), dataOut = data, dataOutLength = data.size)
    }

    /** Reads a small aligned range for format-metadata read-back verification. */
    fun readBlocks(lba: Long, blockCount: Int): ByteArray {
        ensureConnected()
        val capacity = cachedCapacity ?: readCapacity()
        if (lba < 0L || blockCount <= 0) throw IOException("Invalid USB read range.")
        val byteCount = blockCount.toLong() * capacity.blockSize.toLong()
        if (byteCount > FlashPlanner.MAX_TRANSFER_BYTES.toLong() ||
            lba > capacity.blockCount - blockCount.toLong()
        ) {
            throw IOException("USB read range exceeds the safe transfer limit or drive capacity.")
        }
        val buffer = ByteArray(byteCount.toInt())
        execute(readCommand(lba, blockCount), dataIn = buffer, dataInLength = buffer.size)
        return buffer
    }

    /**
     * Flushes pending writes when the drive supports SYNCHRONIZE CACHE (10).
     * Some low-cost USB flash controllers reject this optional command even
     * after every written sector has been read back successfully.
     * @return true when the flush command is supported, false when sense data
     * confirms that the command or its field is unsupported.
     */
    fun synchronizeCache(): Boolean {
        ensureConnected()
        try {
            execute(byteArrayOf(0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0))
            return true
        } catch (rejected: ScsiCommandRejectedException) {
            if (rejected.opcode != 0x35 || rejected.status != 1) throw rejected

            val sense = try {
                execute(
                    byteArrayOf(0x03, 0, 0, 0, 18, 0),
                    dataIn = ByteArray(18),
                    dataInLength = 18
                ) ?: throw IOException("The drive returned no SCSI sense data.")
            } catch (senseError: Exception) {
                throw IOException(
                    "USB drive rejected SYNCHRONIZE CACHE and did not provide valid sense details. " +
                        "The data was written and verified, but cache flushing could not be confirmed.",
                    senseError
                )
            }

            if (isUnsupportedSynchronizeCacheSense(sense)) return false

            val details = decodeSense(sense)?.let {
                "sense key 0x${it.senseKey.toString(16)}, ASC 0x${it.asc.toString(16)}, " +
                    "ASCQ 0x${it.ascq.toString(16)}"
            } ?: "invalid or unsupported sense data"
            throw IOException(
                "USB drive failed to synchronize its write cache ($details). " +
                    "The format was not marked complete.",
                rejected
            )
        }
    }

    private fun execute(
        cdb: ByteArray,
        dataIn: ByteArray? = null,
        dataInLength: Int = dataIn?.size ?: 0,
        dataOut: ByteArray? = null,
        dataOutLength: Int = dataOut?.size ?: 0
    ): ByteArray? {
        if (cdb.isEmpty() || cdb.size > wireCdbLength || cdb.size > 16) {
            throw IOException("This USB device does not support the required SCSI command length.")
        }
        if (dataInLength < 0 || dataInLength > FlashPlanner.MAX_TRANSFER_BYTES ||
            dataOutLength < 0 || dataOutLength > FlashPlanner.MAX_TRANSFER_BYTES
        ) {
            throw IOException("USB transfer is larger than the safe transfer limit.")
        }
        if (dataInLength > 0 && (dataIn == null || dataIn.size < dataInLength)) {
            throw IOException("USB read buffer is too small.")
        }
        if (dataOutLength > 0 && (dataOut == null || dataOut.size < dataOutLength)) {
            throw IOException("USB write buffer is too small.")
        }
        if (dataInLength > 0 && dataOutLength > 0) {
            throw IOException("A USB command cannot read and write data at the same time.")
        }

        ensureConnected()
        val transferLength = if (dataOutLength > 0) dataOutLength else dataInLength
        val tag = nextTag
        nextTag = if (nextTag >= 0x7FFFFFFEL) 1L else nextTag + 1L

        val cbw = ByteArray(31)
        putUInt32LittleEndian(cbw, 0, CBW_SIGNATURE)
        putUInt32LittleEndian(cbw, 4, tag)
        putUInt32LittleEndian(cbw, 8, transferLength.toLong())
        cbw[12] = when {
            dataInLength > 0 -> 0x80.toByte()
            else -> 0
        }
        cbw[13] = 0 // LUN 0; multi-LUN selection is not exposed in this release.
        cbw[14] = if (wireCdbLength == 12) 12.toByte() else cdb.size.toByte()
        System.arraycopy(cdb, 0, cbw, 15, cdb.size)
        transferOut(cbw, cbw.size, "command block")

        if (dataOutLength > 0) {
            transferOut(dataOut!!, dataOutLength, "write data")
        } else if (dataInLength > 0) {
            transferIn(dataIn!!, dataInLength, "read data")
        }

        val csw = ByteArray(13)
        transferIn(csw, csw.size, "command status")
        if (readUInt32LittleEndian(csw, 0) != CSW_SIGNATURE) {
            recoverBot()
            throw IOException("USB Mass Storage returned an invalid command status. Reconnect the drive and retry.")
        }
        if (readUInt32LittleEndian(csw, 4) != tag) {
            recoverBot()
            throw IOException("USB Mass Storage command tag mismatch. Reconnect the drive and retry.")
        }

        val residue = readUInt32LittleEndian(csw, 8)
        val status = csw[12].toInt() and 0xFF
        if (status == 2) {
            recoverBot()
            throw IOException("USB Mass Storage transport reported a phase error. The flash was stopped.")
        }
        if (status != 0) {
            throw ScsiCommandRejectedException(cdb[0].toInt() and 0xFF, status)
        }
        if (residue != 0L) {
            throw IOException("USB drive completed a command with $residue bytes missing.")
        }

        return if (dataInLength > 0) dataIn else null
    }

    private fun readCapacity16Command(): ByteArray {
        return ByteArray(16).apply {
            this[0] = 0x9E.toByte()
            this[1] = 0x10
            putUInt32BigEndian(this, 10, 32L)
        }
    }

    private fun writeCommand(lba: Long, blocks: Int): ByteArray {
        return if (use16ByteCommands) write16(lba, blocks) else write10(lba, blocks)
    }

    private fun readCommand(lba: Long, blocks: Int): ByteArray {
        return if (use16ByteCommands) read16(lba, blocks) else read10(lba, blocks)
    }

    private fun write10(lba: Long, blocks: Int): ByteArray {
        if (lba < 0L || lba > 0xFFFFFFFFL) {
            throw IOException("USB block address needs 16-byte SCSI commands.")
        }
        val cdb = ByteArray(10)
        cdb[0] = 0x2A
        putUInt32BigEndian(cdb, 2, lba)
        cdb[7] = ((blocks ushr 8) and 0xFF).toByte()
        cdb[8] = (blocks and 0xFF).toByte()
        return cdb
    }

    private fun read10(lba: Long, blocks: Int): ByteArray {
        if (lba < 0L || lba > 0xFFFFFFFFL) {
            throw IOException("USB block address needs 16-byte SCSI commands.")
        }
        val cdb = ByteArray(10)
        cdb[0] = 0x28
        putUInt32BigEndian(cdb, 2, lba)
        cdb[7] = ((blocks ushr 8) and 0xFF).toByte()
        cdb[8] = (blocks and 0xFF).toByte()
        return cdb
    }

    private fun write16(lba: Long, blocks: Int): ByteArray {
        if (wireCdbLength < 16) throw IOException("USB device cannot use 16-byte write commands.")
        val cdb = ByteArray(16)
        cdb[0] = 0x8A.toByte()
        putUInt64BigEndian(cdb, 2, lba)
        putUInt32BigEndian(cdb, 10, blocks.toLong())
        return cdb
    }

    private fun read16(lba: Long, blocks: Int): ByteArray {
        if (wireCdbLength < 16) throw IOException("USB device cannot use 16-byte read commands.")
        val cdb = ByteArray(16)
        cdb[0] = 0x88.toByte()
        putUInt64BigEndian(cdb, 2, lba)
        putUInt32BigEndian(cdb, 10, blocks.toLong())
        return cdb
    }

    private fun transferOut(data: ByteArray, length: Int, description: String) {
        var offset = 0
        while (offset < length) {
            ensureConnected()
            val count = connection.bulkTransfer(bulkOut, data, offset, length - offset, IO_TIMEOUT_MS)
            if (count <= 0) {
                val error = transferError(description, count)
                recoverBot()
                throw error
            }
            offset += count
        }
    }

    private fun transferIn(data: ByteArray, length: Int, description: String) {
        var offset = 0
        while (offset < length) {
            ensureConnected()
            val count = connection.bulkTransfer(bulkIn, data, offset, length - offset, IO_TIMEOUT_MS)
            if (count <= 0) {
                val error = transferError(description, count)
                recoverBot()
                throw error
            }
            offset += count
        }
    }

    private fun transferError(description: String, result: Int): IOException {
        return if (manager.deviceList[device.deviceName] == null) {
            IOException("USB device disconnected during $description.")
        } else {
            IOException("USB $description transfer failed or timed out (result $result).")
        }
    }

    /**
     * BOT reset + endpoint halt clear. This is recovery only; a failed write is
     * never automatically replayed because its completion state may be unknown.
     */
    private fun recoverBot() {
        if (manager.deviceList[device.deviceName] == null) return
        val empty = ByteArray(0)
        try {
            connection.controlTransfer(0x21, 0xFF, 0, usbInterface.id, empty, 0, RESET_TIMEOUT_MS)
        } catch (_: Exception) {
        }
        try {
            connection.controlTransfer(0x02, 0x01, 0, bulkIn.address, empty, 0, RESET_TIMEOUT_MS)
        } catch (_: Exception) {
        }
        try {
            connection.controlTransfer(0x02, 0x01, 0, bulkOut.address, empty, 0, RESET_TIMEOUT_MS)
        } catch (_: Exception) {
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            val count = input.read(buffer, offset, length - offset)
            if (count < 0) throw IOException("The ISO ended unexpectedly.")
            if (count == 0) {
                val single = input.read()
                if (single < 0) throw IOException("The ISO ended unexpectedly.")
                buffer[offset++] = single.toByte()
            } else {
                offset += count
            }
        }
    }

    override fun close() {
        try {
            connection.releaseInterface(usbInterface)
        } catch (_: Exception) {
        }
        connection.close()
    }

    companion object {
        private const val IO_TIMEOUT_MS = 30000
        private const val RESET_TIMEOUT_MS = 1000
        private const val CBW_SIGNATURE = 0x43425355L
        private const val CSW_SIGNATURE = 0x53425355L

        internal data class SenseInfo(val senseKey: Int, val asc: Int, val ascq: Int)

        internal fun decodeSense(sense: ByteArray): SenseInfo? {
            if (sense.isEmpty()) return null
            return when (sense[0].toInt() and 0x7F) {
                0x70, 0x71 -> {
                    if (sense.size < 14) null else SenseInfo(
                        sense[2].toInt() and 0x0F,
                        sense[12].toInt() and 0xFF,
                        sense[13].toInt() and 0xFF
                    )
                }
                0x72, 0x73 -> {
                    if (sense.size < 4) null else SenseInfo(
                        sense[1].toInt() and 0x0F,
                        sense[2].toInt() and 0xFF,
                        sense[3].toInt() and 0xFF
                    )
                }
                else -> null
            }
        }

        internal fun isUnsupportedSynchronizeCacheSense(sense: ByteArray): Boolean {
            val info = decodeSense(sense) ?: return false
            return info.senseKey == 0x05 && (info.asc == 0x20 || info.asc == 0x24)
        }

        // Common BOT block-storage command sets. CBI and UAS need different
        // transports and are deliberately excluded rather than misidentified.
        private fun isBotBlockSubclass(subclass: Int): Boolean {
            return subclass == 0x01 || // RBC
                subclass == 0x04 || // UFI
                subclass == 0x05 || // SFF-8070i
                subclass == 0x06 // SCSI transparent
        }

        fun hasSupportedInterface(device: UsbDevice): Boolean {
            for (i in 0 until device.interfaceCount) {
                val candidate = device.getInterface(i)
                if (candidate.interfaceClass != UsbConstants.USB_CLASS_MASS_STORAGE ||
                    !isBotBlockSubclass(candidate.interfaceSubclass) ||
                    candidate.interfaceProtocol != 0x50
                ) continue

                val hasIn = (0 until candidate.endpointCount).any {
                    val endpoint = candidate.getEndpoint(it)
                    endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        endpoint.direction == UsbConstants.USB_DIR_IN
                }
                val hasOut = (0 until candidate.endpointCount).any {
                    val endpoint = candidate.getEndpoint(it)
                    endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        endpoint.direction == UsbConstants.USB_DIR_OUT
                }
                if (hasIn && hasOut) return true
            }
            return false
        }

        fun open(manager: UsbManager, device: UsbDevice): UsbMassStorage {
            if (manager.deviceList[device.deviceName] == null) {
                throw IOException("USB device is no longer connected.")
            }

            val connection = manager.openDevice(device)
                ?: throw IOException("Android could not open the USB device. Check OTG power and USB permission.")

            try {
                for (i in 0 until device.interfaceCount) {
                    val candidate = device.getInterface(i)
                    if (candidate.interfaceClass != UsbConstants.USB_CLASS_MASS_STORAGE ||
                        !isBotBlockSubclass(candidate.interfaceSubclass) ||
                        candidate.interfaceProtocol != 0x50
                    ) continue

                    var inEndpoint: UsbEndpoint? = null
                    var outEndpoint: UsbEndpoint? = null
                    for (j in 0 until candidate.endpointCount) {
                        val endpoint = candidate.getEndpoint(j)
                        if (endpoint.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                        if (endpoint.direction == UsbConstants.USB_DIR_IN && inEndpoint == null) inEndpoint = endpoint
                        if (endpoint.direction == UsbConstants.USB_DIR_OUT && outEndpoint == null) outEndpoint = endpoint
                    }

                    if (inEndpoint != null && outEndpoint != null) {
                        if (!connection.claimInterface(candidate, true)) continue
                        val cdbLength = if (candidate.interfaceSubclass == 0x04 ||
                            candidate.interfaceSubclass == 0x05
                        ) 12 else 16
                        return UsbMassStorage(
                            manager,
                            device,
                            connection,
                            candidate,
                            inEndpoint,
                            outEndpoint,
                            cdbLength
                        )
                    }
                }
                throw IOException(
                    "No supported USB Mass Storage BOT interface was found. " +
                        "This drive may use UAS, CBI, or a vendor-specific protocol."
                )
            } catch (error: Exception) {
                connection.close()
                throw error
            }
        }

        private fun readUInt32BigEndian(buffer: ByteArray, offset: Int): Long {
            return ((buffer[offset].toLong() and 0xFF) shl 24) or
                ((buffer[offset + 1].toLong() and 0xFF) shl 16) or
                ((buffer[offset + 2].toLong() and 0xFF) shl 8) or
                (buffer[offset + 3].toLong() and 0xFF)
        }

        private fun readUInt64BigEndian(buffer: ByteArray, offset: Int): Long {
            var value = 0L
            for (index in 0 until 8) {
                value = (value shl 8) or (buffer[offset + index].toLong() and 0xFF)
            }
            return value
        }

        private fun readUInt32LittleEndian(buffer: ByteArray, offset: Int): Long {
            return (buffer[offset].toLong() and 0xFF) or
                ((buffer[offset + 1].toLong() and 0xFF) shl 8) or
                ((buffer[offset + 2].toLong() and 0xFF) shl 16) or
                ((buffer[offset + 3].toLong() and 0xFF) shl 24)
        }

        private fun putUInt32BigEndian(buffer: ByteArray, offset: Int, value: Long) {
            buffer[offset] = ((value ushr 24) and 0xFF).toByte()
            buffer[offset + 1] = ((value ushr 16) and 0xFF).toByte()
            buffer[offset + 2] = ((value ushr 8) and 0xFF).toByte()
            buffer[offset + 3] = (value and 0xFF).toByte()
        }

        private fun putUInt64BigEndian(buffer: ByteArray, offset: Int, value: Long) {
            for (index in 0 until 8) {
                buffer[offset + 7 - index] = ((value ushr (index * 8)) and 0xFF).toByte()
            }
        }

        private fun putUInt32LittleEndian(buffer: ByteArray, offset: Int, value: Long) {
            buffer[offset] = (value and 0xFF).toByte()
            buffer[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            buffer[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            buffer[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }
    }
}

/**
 * Pure Kotlin transfer calculations are isolated so their limits can be
 * covered by fast local unit tests without a physical USB drive.
 */
internal object FlashPlanner {
    const val MAX_TRANSFER_BYTES = 16 * 1024

    fun blocksNeeded(imageSize: Long, blockSize: Int, capacityBlocks: Long): Long {
        require(imageSize > 0L) { "The ISO image is empty." }
        require(blockSize in 1..MAX_TRANSFER_BYTES) { "Unsupported USB sector size: $blockSize bytes." }
        require(capacityBlocks > 0L) { "USB drive reported an invalid capacity." }

        // Avoid imageSize + blockSize - 1, which can overflow for very large files.
        val blocks = 1L + ((imageSize - 1L) / blockSize.toLong())
        require(blocks <= capacityBlocks) { "The selected USB drive is too small for this ISO image." }
        return blocks
    }

    fun maxBlocksPerTransfer(blockSize: Int): Int {
        require(blockSize in 1..MAX_TRANSFER_BYTES) { "Unsupported USB sector size: $blockSize bytes." }
        return min(MAX_TRANSFER_BYTES / blockSize, 0xFFFF).also {
            require(it >= 1) { "USB sector size is not supported." }
        }
    }

    fun transferSize(blockCount: Int, blockSize: Int): Int {
        require(blockCount > 0) { "Transfer must contain at least one block." }
        val bytes = blockCount.toLong() * blockSize.toLong()
        require(bytes in 1..MAX_TRANSFER_BYTES.toLong()) { "Transfer exceeds the 16 KiB memory limit." }
        return bytes.toInt()
    }

    fun progressPercent(completed: Long, total: Long): Int {
        if (total <= 0L || completed <= 0L) return 0
        return ((completed.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
    }
}
