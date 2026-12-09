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
import kotlin.math.min

class UsbMassStorage private constructor(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint
) : Closeable {

    data class Capacity(val blockCount: Long, val blockSize: Int)

    private var nextTag = 1

    fun flash(input: InputStream, imageSize: Long, onProgress: (Long, Long) -> Unit) {
        if (imageSize <= 0L) throw IOException("The ISO image is empty.")
        val capacity = readCapacity()
        if (capacity.blockSize <= 0 || capacity.blockSize > MAX_TRANSFER_BYTES) {
            throw IOException("Unsupported USB sector size: " + capacity.blockSize + " bytes.")
        }

        val blocksNeeded = (imageSize + capacity.blockSize - 1L) / capacity.blockSize
        if (blocksNeeded > capacity.blockCount) {
            throw IOException("The USB drive is too small for this ISO image.")
        }

        val maxBlocksPerTransfer = min(
            MAX_TRANSFER_BYTES / capacity.blockSize,
            MAX_SCSI_BLOCKS_PER_COMMAND
        )
        if (maxBlocksPerTransfer < 1) {
            throw IOException("The USB drive sector size is not supported.")
        }

        var currentLba = 0L
        var sourceBytesWritten = 0L
        while (currentLba < blocksNeeded) {
            val blockCount = min(maxBlocksPerTransfer.toLong(), blocksNeeded - currentLba).toInt()
            val transferSize = blockCount * capacity.blockSize
            val expected = ByteArray(transferSize)
            val validBytes = min(imageSize - sourceBytesWritten, transferSize.toLong()).toInt()
            readFully(input, expected, validBytes)

            execute(write10(currentLba, blockCount), dataOut = expected)
            val actual = execute(read10(currentLba, blockCount), dataInLength = transferSize)
                ?: throw IOException("USB read-back returned no data.")

            if (!NativeVerifier.sameBytes(expected, actual)) {
                throw IOException("Verification failed near USB block " + currentLba + ". The drive may be unreliable.")
            }

            sourceBytesWritten += validBytes.toLong()
            currentLba += blockCount.toLong()
            onProgress(sourceBytesWritten, imageSize)
        }

        if (input.read() != -1) {
            throw IOException("The ISO file changed while it was being flashed.")
        }

        execute(byteArrayOf(0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0))
    }

    private fun readCapacity(): Capacity {
        val response = execute(byteArrayOf(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0), dataInLength = 8)
            ?: throw IOException("USB drive did not return its capacity.")
        if (response.size != 8) throw IOException("Invalid READ CAPACITY response.")

        val lastLba = readUInt32BigEndian(response, 0)
        val blockSize = readUInt32BigEndian(response, 4)
        if (lastLba == 0xFFFFFFFFL) {
            throw IOException("This very large USB device needs READ CAPACITY(16), not supported yet.")
        }
        if (blockSize <= 0L || blockSize > Int.MAX_VALUE) {
            throw IOException("USB drive reported an invalid sector size.")
        }
        return Capacity(lastLba + 1L, blockSize.toInt())
    }

    private fun execute(
        cdb: ByteArray,
        dataInLength: Int = 0,
        dataOut: ByteArray? = null
    ): ByteArray? {
        if (cdb.isEmpty() || cdb.size > 16) throw IOException("Invalid SCSI command.")
        if (dataInLength < 0 || dataInLength > MAX_TRANSFER_BYTES) {
            throw IOException("USB transfer is larger than the safe transfer limit.")
        }
        if (dataOut != null && dataOut.size > MAX_TRANSFER_BYTES) {
            throw IOException("USB transfer is larger than the safe transfer limit.")
        }
        if (dataInLength > 0 && dataOut != null) {
            throw IOException("A USB command cannot read and write data at the same time.")
        }

        val transferLength = if (dataOut != null) dataOut.size else dataInLength
        val tag = nextTag++
        val cbw = ByteArray(31)
        putUInt32LittleEndian(cbw, 0, CBW_SIGNATURE)
        putUInt32LittleEndian(cbw, 4, tag.toLong())
        putUInt32LittleEndian(cbw, 8, transferLength.toLong())
        cbw[12] = if (dataInLength > 0) 0x80.toByte() else 0
        cbw[13] = 0
        cbw[14] = cdb.size.toByte()
        System.arraycopy(cdb, 0, cbw, 15, cdb.size)
        transferOut(cbw)

        var inputData: ByteArray? = null
        if (dataOut != null) {
            transferOut(dataOut)
        } else if (dataInLength > 0) {
            inputData = ByteArray(dataInLength)
            transferIn(inputData)
        }

        val csw = ByteArray(13)
        transferIn(csw)
        if (readUInt32LittleEndian(csw, 0) != CSW_SIGNATURE) {
            throw IOException("USB Mass Storage returned an invalid command status.")
        }
        if (readUInt32LittleEndian(csw, 4) != tag.toLong()) {
            throw IOException("USB Mass Storage command tag mismatch.")
        }
        if ((csw[12].toInt() and 0xFF) != 0) {
            throw IOException("USB drive rejected a SCSI command (status " +
                (csw[12].toInt() and 0xFF) + ").")
        }
        return inputData
    }

    private fun write10(lba: Long, blocks: Int): ByteArray {
        val cdb = ByteArray(10)
        cdb[0] = 0x2A
        putUInt32BigEndian(cdb, 2, lba)
        cdb[7] = ((blocks ushr 8) and 0xFF).toByte()
        cdb[8] = (blocks and 0xFF).toByte()
        return cdb
    }

    private fun read10(lba: Long, blocks: Int): ByteArray {
        val cdb = ByteArray(10)
        cdb[0] = 0x28
        putUInt32BigEndian(cdb, 2, lba)
        cdb[7] = ((blocks ushr 8) and 0xFF).toByte()
        cdb[8] = (blocks and 0xFF).toByte()
        return cdb
    }

    private fun transferOut(data: ByteArray) {
        val result = connection.bulkTransfer(bulkOut, data, data.size, IO_TIMEOUT_MS)
        if (result != data.size) {
            throw IOException("USB write transfer failed (" + result + " of " + data.size + " bytes).")
        }
    }

    private fun transferIn(data: ByteArray) {
        val result = connection.bulkTransfer(bulkIn, data, data.size, IO_TIMEOUT_MS)
        if (result != data.size) {
            throw IOException("USB read transfer failed (" + result + " of " + data.size + " bytes).")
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
        private const val MAX_TRANSFER_BYTES = 16 * 1024
        private const val MAX_SCSI_BLOCKS_PER_COMMAND = 0xFFFF
        private const val IO_TIMEOUT_MS = 30000
        private const val CBW_SIGNATURE = 0x43425355L
        private const val CSW_SIGNATURE = 0x53425355L

        fun hasSupportedInterface(device: UsbDevice): Boolean {
            for (i in 0 until device.interfaceCount) {
                val usbInterface = device.getInterface(i)
                if (usbInterface.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                    usbInterface.interfaceSubclass == 0x06 &&
                    usbInterface.interfaceProtocol == 0x50
                ) {
                    val hasIn = (0 until usbInterface.endpointCount).any {
                        val endpoint = usbInterface.getEndpoint(it)
                        endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                            endpoint.direction == UsbConstants.USB_DIR_IN
                    }
                    val hasOut = (0 until usbInterface.endpointCount).any {
                        val endpoint = usbInterface.getEndpoint(it)
                        endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                            endpoint.direction == UsbConstants.USB_DIR_OUT
                    }
                    if (hasIn && hasOut) return true
                }
            }
            return false
        }

        fun open(manager: UsbManager, device: UsbDevice): UsbMassStorage {
            val connection = manager.openDevice(device)
                ?: throw IOException("Android could not open the USB device.")
            try {
                for (i in 0 until device.interfaceCount) {
                    val usbInterface = device.getInterface(i)
                    if (usbInterface.interfaceClass != UsbConstants.USB_CLASS_MASS_STORAGE ||
                        usbInterface.interfaceSubclass != 0x06 ||
                        usbInterface.interfaceProtocol != 0x50
                    ) continue

                    var inEndpoint: UsbEndpoint? = null
                    var outEndpoint: UsbEndpoint? = null
                    for (j in 0 until usbInterface.endpointCount) {
                        val endpoint = usbInterface.getEndpoint(j)
                        if (endpoint.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                        if (endpoint.direction == UsbConstants.USB_DIR_IN) inEndpoint = endpoint
                        if (endpoint.direction == UsbConstants.USB_DIR_OUT) outEndpoint = endpoint
                    }

                    if (inEndpoint != null && outEndpoint != null) {
                        if (!connection.claimInterface(usbInterface, true)) {
                            throw IOException("Could not claim the USB Mass Storage interface.")
                        }
                        return UsbMassStorage(connection, usbInterface, inEndpoint, outEndpoint)
                    }
                }
                throw IOException("No supported USB Mass Storage BOT interface was found.")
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

        private fun putUInt32LittleEndian(buffer: ByteArray, offset: Int, value: Long) {
            buffer[offset] = (value and 0xFF).toByte()
            buffer[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            buffer[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            buffer[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }
    }
}

internal object NativeVerifier {
    init {
        System.loadLibrary("kixverify")
    }

    external fun sameBytes(first: ByteArray, second: ByteArray): Boolean
}
