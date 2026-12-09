package com.kix.usbflasher

import java.io.IOException
import java.nio.charset.Charset
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import kotlin.math.min

internal enum class UsbPartitionScheme { MBR, GPT }

internal enum class UsbBootTarget {
    DATA_ONLY,
    LEGACY_BIOS,
    UEFI;

    fun resolveScheme(requested: UsbPartitionScheme): UsbPartitionScheme = when (this) {
        DATA_ONLY -> requested
        LEGACY_BIOS -> UsbPartitionScheme.MBR
        UEFI -> UsbPartitionScheme.GPT
    }

    fun gptPartitionTypeGuid(): String = when (this) {
        UEFI -> "C12A7328-F81F-11D2-BA4B-00A0C93EC93B"
        else -> "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"
    }
}

internal data class UsbFormatLayout(
    val partitionStart: Long,
    val partitionBlocks: Long,
    val sectorsPerCluster: Int,
    val fatSectors: Long,
    val clusterCount: Long,
    val backupEntriesLba: Long,
    val entrySectors: Int
)

/**
 * Creates a single-partition FAT32 data volume directly through USB Mass Storage.
 * This formatter does not copy an ISO or install a bootloader.
 */
internal object UsbFormatter {
    private const val RESERVED_SECTORS = 32
    private const val FAT_COUNT = 2
    private const val GPT_ENTRY_COUNT = 128
    private const val GPT_ENTRY_SIZE = 128
    private const val GPT_HEADER_SIZE = 92
    private const val PARTITION_START = 2048L
    private const val MAX_FAT32_SECTORS = 0xFFFFFFFFL
    private const val MAX_FAT32_CLUSTERS = 0x0FFFFFF5L
    private const val FAT32_MIN_CLUSTERS = 65525L
    private const val GPT_BASIC_DATA_GUID = "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"

    fun calculateLayout(
        capacityBlocks: Long,
        blockSize: Int,
        scheme: UsbPartitionScheme,
        requestedClusterBytes: Int = 0
    ): UsbFormatLayout {
        require(capacityBlocks > PARTITION_START + 4096L) { "USB drive is too small to format safely." }
        require(blockSize in listOf(512, 1024, 2048, 4096)) {
            "FAT32 formatting supports 512, 1024, 2048, or 4096-byte USB sectors."
        }

        val entrySectors = ceilDiv(GPT_ENTRY_COUNT.toLong() * GPT_ENTRY_SIZE, blockSize.toLong()).toInt()
        val partitionStart = when (scheme) {
            UsbPartitionScheme.MBR -> PARTITION_START
            UsbPartitionScheme.GPT -> maxOf(PARTITION_START, 2L + entrySectors)
        }
        val lastUsable = when (scheme) {
            UsbPartitionScheme.MBR -> capacityBlocks - 1L
            UsbPartitionScheme.GPT -> capacityBlocks - entrySectors - 2L
        }
        require(lastUsable >= partitionStart) { "USB drive is too small for the selected partition table." }

        var partitionBlocks = lastUsable - partitionStart + 1L
        if (scheme == UsbPartitionScheme.MBR) {
            val addressable = MAX_FAT32_SECTORS - partitionStart + 1L
            partitionBlocks = min(partitionBlocks, addressable)
        }
        partitionBlocks = min(partitionBlocks, MAX_FAT32_SECTORS)
        require(partitionBlocks > 0L) { "No usable USB space is available." }

        val partitionBytes = partitionBlocks.toDouble() * blockSize.toDouble()
        val clusterBytes = when (requestedClusterBytes) {
            0 -> if (partitionBytes < 2.0 * 1024.0 * 1024.0 * 1024.0) 4096 else 32768
            4096, 8192, 16384, 32768 -> requestedClusterBytes
            else -> throw IllegalArgumentException("Unsupported FAT32 allocation unit size.")
        }
        require(clusterBytes >= blockSize && clusterBytes % blockSize == 0) {
            "The selected allocation unit is incompatible with the USB sector size."
        }

        val sectorsPerCluster = clusterBytes / blockSize
        require(sectorsPerCluster in 1..128 &&
            (sectorsPerCluster and (sectorsPerCluster - 1)) == 0
        ) { "Invalid FAT32 sectors-per-cluster value." }

        var fatSectors = 1L
        var clusterCount = 0L
        var stable = false
        repeat(64) {
            val dataSectors = partitionBlocks - RESERVED_SECTORS - FAT_COUNT.toLong() * fatSectors
            require(dataSectors > 0L) { "USB partition is too small for FAT32 metadata." }
            clusterCount = dataSectors / sectorsPerCluster.toLong()
            val requiredFatSectors = ceilDiv((clusterCount + 2L) * 4L, blockSize.toLong())
            if (requiredFatSectors == fatSectors) {
                stable = true
                return@repeat
            }
            fatSectors = requiredFatSectors
        }
        require(stable) { "Could not calculate a stable FAT32 layout." }

        val dataSectors = partitionBlocks - RESERVED_SECTORS - FAT_COUNT.toLong() * fatSectors
        clusterCount = dataSectors / sectorsPerCluster.toLong()
        require(clusterCount in FAT32_MIN_CLUSTERS..MAX_FAT32_CLUSTERS) {
            "This drive and allocation unit cannot form a standards-compliant FAT32 volume. Try another allocation unit or a larger drive."
        }

        val backupEntriesLba = if (scheme == UsbPartitionScheme.GPT) capacityBlocks - 1L - entrySectors else 0L
        return UsbFormatLayout(
            partitionStart,
            partitionBlocks,
            sectorsPerCluster,
            fatSectors,
            clusterCount,
            backupEntriesLba,
            entrySectors
        )
    }

    fun format(
        storage: UsbMassStorage,
        scheme: UsbPartitionScheme,
        volumeLabel: String,
        requestedClusterBytes: Int,
        quickFormat: Boolean,
        bootTarget: UsbBootTarget,
        onProgress: (Long, Long) -> Unit
    ): Boolean {
        val capacity = storage.readCapacity()
        val effectiveScheme = bootTarget.resolveScheme(scheme)
        val layout = try {
            calculateLayout(capacity.blockCount, capacity.blockSize, effectiveScheme, requestedClusterBytes)
        } catch (error: IllegalArgumentException) {
            throw IOException(error.message ?: "Unable to calculate a safe FAT32 layout.", error)
        }
        val blockSize = capacity.blockSize
        val workBlocks = if (quickFormat) {
            layout.fatSectors * FAT_COUNT + layout.sectorsPerCluster.toLong()
        } else {
            layout.partitionBlocks
        }
        val totalWork = workBlocks * blockSize.toLong()
        var completed = 0L

        if (quickFormat) {
            val fat1 = layout.partitionStart + RESERVED_SECTORS
            val fat2 = fat1 + layout.fatSectors
            completed += zeroRange(storage, fat1, layout.fatSectors, blockSize)
            reportDataProgress(completed, totalWork, onProgress)
            completed += zeroRange(storage, fat2, layout.fatSectors, blockSize)
            reportDataProgress(completed, totalWork, onProgress)
            val dataStart = fat2 + layout.fatSectors
            completed += zeroRange(storage, dataStart, layout.sectorsPerCluster.toLong(), blockSize)
            reportDataProgress(completed, totalWork, onProgress)
        } else {
            completed = zeroRange(storage, layout.partitionStart, layout.partitionBlocks, blockSize)
            reportDataProgress(completed, totalWork, onProgress)
        }

        val serial = SecureRandom().nextInt().toLong() and 0xFFFFFFFFL
        val bootSector = createFatBootSector(blockSize, layout, volumeLabel, serial)
        val fsInfo = createFsInfoSector(blockSize, layout.clusterCount)
        val fatFirstSector = ByteArray(blockSize).apply {
            putUInt32Le(this, 0, 0x0FFFFFF8L)
            putUInt32Le(this, 4, 0xFFFFFFFFL)
            putUInt32Le(this, 8, 0x0FFFFFFFL)
        }
        val fat1 = layout.partitionStart + RESERVED_SECTORS
        val fat2 = fat1 + layout.fatSectors
        val dataStart = fat2 + layout.fatSectors

        val rootDirectory = ByteArray(blockSize).apply {
            val labelBytes = normalizeLabel(volumeLabel).toByteArray(Charsets.US_ASCII)
            System.arraycopy(labelBytes, 0, this, 0, min(labelBytes.size, 11))
            this[11] = 0x08
        }
        writeAndVerify(storage, fat1, fatFirstSector, blockSize)
        writeAndVerify(storage, fat2, fatFirstSector, blockSize)
        writeAndVerify(storage, dataStart, rootDirectory, blockSize)
        writeAndVerify(storage, layout.partitionStart, bootSector, blockSize)
        writeAndVerify(storage, layout.partitionStart + 1L, fsInfo, blockSize)
        writeAndVerify(storage, layout.partitionStart + 6L, bootSector, blockSize)
        writeAndVerify(storage, layout.partitionStart + 7L, fsInfo, blockSize)

        if (effectiveScheme == UsbPartitionScheme.GPT) {
            val diskGuid = UUID.randomUUID()
            val partitionGuid = UUID.randomUUID()
            val entries = createGptEntries(blockSize, layout, partitionGuid, bootTarget)
            val entriesCrc = crc32(entries)
            val backupHeader = createGptHeader(
                blockSize, capacity.blockCount - 1L, 1L, layout.partitionStart,
                layout.partitionStart + layout.partitionBlocks - 1L, diskGuid,
                layout.backupEntriesLba, entriesCrc
            )
            val primaryHeader = createGptHeader(
                blockSize, 1L, capacity.blockCount - 1L, layout.partitionStart,
                layout.partitionStart + layout.partitionBlocks - 1L, diskGuid,
                2L, entriesCrc
            )
            writeAndVerify(storage, layout.backupEntriesLba, entries, blockSize)
            writeAndVerify(storage, capacity.blockCount - 1L, backupHeader, blockSize)
            writeAndVerify(storage, 2L, entries, blockSize)
            writeAndVerify(storage, 1L, primaryHeader, blockSize)
        }

        if (effectiveScheme == UsbPartitionScheme.MBR) {
            // Remove stale GPT metadata when converting an existing GPT drive to MBR.
            val zeroSector = ByteArray(blockSize)
            writeAndVerify(storage, 1L, zeroSector, blockSize)
            writeAndVerify(storage, 2L, zeroSector, blockSize)
            writeAndVerify(storage, capacity.blockCount - 1L, zeroSector, blockSize)
            val oldBackupEntriesLba = capacity.blockCount - 1L - layout.entrySectors.toLong()
            if (oldBackupEntriesLba > 0L) {
                writeAndVerify(storage, oldBackupEntriesLba, ByteArray(layout.entrySectors * blockSize), blockSize)
            }
        }

        val mbr = createMbr(blockSize, capacity.blockCount, layout, effectiveScheme, bootTarget)
        writeAndVerify(storage, 0L, mbr, blockSize)
        val cacheSyncSupported = storage.synchronizeCache()
        onProgress(totalWork, totalWork)
        return cacheSyncSupported
    }

    private fun reportDataProgress(
        completed: Long,
        totalWork: Long,
        onProgress: (Long, Long) -> Unit
    ) {
        // Keep the UI below 100% until metadata verification and cache finalization finish.
        val reserved = maxOf(1L, totalWork / 100L)
        val dataPhaseLimit = (totalWork - reserved).coerceAtLeast(0L)
        onProgress(min(completed, dataPhaseLimit), totalWork)
    }

    private fun zeroRange(
        storage: UsbMassStorage,
        startLba: Long,
        blockCount: Long,
        blockSize: Int
    ): Long {
        val blocksPerChunk = min(FlashPlanner.MAX_TRANSFER_BYTES / blockSize, 0xFFFF)
        require(blocksPerChunk > 0) { "Unsupported USB sector size." }
        val zeroBuffer = ByteArray(blocksPerChunk * blockSize)
        var done = 0L
        while (done < blockCount) {
            val count = min(blocksPerChunk.toLong(), blockCount - done).toInt()
            val bytes = count * blockSize
            val buffer = if (bytes == zeroBuffer.size) zeroBuffer else zeroBuffer.copyOf(bytes)
            storage.writeBlocks(startLba + done, buffer)
            done += count.toLong()
        }
        return done * blockSize.toLong()
    }

    private fun writeAndVerify(storage: UsbMassStorage, lba: Long, expected: ByteArray, blockSize: Int) {
        storage.writeBlocks(lba, expected)
        val actual = storage.readBlocks(lba, expected.size / blockSize)
        if (!expected.contentEquals(actual)) {
            throw IOException("USB format metadata verification failed at sector $lba.")
        }
    }

    private fun createMbr(
        blockSize: Int,
        capacityBlocks: Long,
        layout: UsbFormatLayout,
        scheme: UsbPartitionScheme,
        bootTarget: UsbBootTarget
    ): ByteArray {
        val sector = ByteArray(blockSize)
        val entry = 446
        if (scheme == UsbPartitionScheme.GPT) {
            sector[entry + 4] = 0xEE.toByte()
            putUInt32Le(sector, entry + 8, 1L)
            putUInt32Le(sector, entry + 12, min(capacityBlocks - 1L, MAX_FAT32_SECTORS))
        } else {
            // Active flag is a firmware hint only; this formatter does not install BIOS boot code.
            sector[entry] = if (bootTarget == UsbBootTarget.LEGACY_BIOS) 0x80.toByte() else 0
            writeChs(sector, entry + 1)
            sector[entry + 4] = 0x0C
            writeChs(sector, entry + 5)
            putUInt32Le(sector, entry + 8, layout.partitionStart)
            putUInt32Le(sector, entry + 12, layout.partitionBlocks)
        }
        sector[510] = 0x55
        sector[511] = 0xAA.toByte()
        return sector
    }

    private fun writeChs(target: ByteArray, offset: Int) {
        target[offset] = 0xFE.toByte()
        target[offset + 1] = 0xFF.toByte()
        target[offset + 2] = 0xFF.toByte()
    }

    private fun createGptEntries(
        blockSize: Int,
        layout: UsbFormatLayout,
        partitionGuid: UUID,
        bootTarget: UsbBootTarget
    ): ByteArray {
        val entries = ByteArray(layout.entrySectors * blockSize)
        val typeGuid = uuidToGptBytes(UUID.fromString(bootTarget.gptPartitionTypeGuid()))
        val uniqueGuid = uuidToGptBytes(partitionGuid)
        System.arraycopy(typeGuid, 0, entries, 0, 16)
        System.arraycopy(uniqueGuid, 0, entries, 16, 16)
        putUInt64Le(entries, 32, layout.partitionStart)
        putUInt64Le(entries, 40, layout.partitionStart + layout.partitionBlocks - 1L)
        val name = "KIX USB".toByteArray(Charset.forName("UTF-16LE"))
        System.arraycopy(name, 0, entries, 56, min(name.size, 72))
        return entries
    }

    private fun createGptHeader(
        blockSize: Int,
        currentLba: Long,
        backupLba: Long,
        firstUsable: Long,
        lastUsable: Long,
        diskGuid: UUID,
        entriesLba: Long,
        entriesCrc: Long
    ): ByteArray {
        val header = ByteArray(blockSize)
        putAscii(header, 0, "EFI PART")
        putUInt32Le(header, 8, 0x00010000L)
        putUInt32Le(header, 12, GPT_HEADER_SIZE.toLong())
        putUInt64Le(header, 24, currentLba)
        putUInt64Le(header, 32, backupLba)
        putUInt64Le(header, 40, firstUsable)
        putUInt64Le(header, 48, lastUsable)
        System.arraycopy(uuidToGptBytes(diskGuid), 0, header, 56, 16)
        putUInt64Le(header, 72, entriesLba)
        putUInt32Le(header, 80, GPT_ENTRY_COUNT.toLong())
        putUInt32Le(header, 84, GPT_ENTRY_SIZE.toLong())
        putUInt32Le(header, 88, entriesCrc)
        val crcInput = header.copyOf(GPT_HEADER_SIZE)
        putUInt32Le(crcInput, 16, 0L)
        putUInt32Le(header, 16, crc32(crcInput))
        return header
    }

    private fun createFatBootSector(
        blockSize: Int,
        layout: UsbFormatLayout,
        label: String,
        serial: Long
    ): ByteArray {
        val sector = ByteArray(blockSize)
        sector[0] = 0xEB.toByte()
        sector[1] = 0x58
        sector[2] = 0x90.toByte()
        putAscii(sector, 3, "KIXFAT32")
        putUInt16Le(sector, 11, blockSize)
        sector[13] = layout.sectorsPerCluster.toByte()
        putUInt16Le(sector, 14, RESERVED_SECTORS)
        sector[16] = FAT_COUNT.toByte()
        putUInt16Le(sector, 17, 0)
        putUInt16Le(sector, 19, 0)
        sector[21] = 0xF8.toByte()
        putUInt16Le(sector, 22, 0)
        putUInt16Le(sector, 24, 63)
        putUInt16Le(sector, 26, 255)
        putUInt32Le(sector, 28, layout.partitionStart)
        putUInt32Le(sector, 32, layout.partitionBlocks)
        putUInt32Le(sector, 36, layout.fatSectors)
        putUInt16Le(sector, 40, 0)
        putUInt16Le(sector, 42, 0)
        putUInt32Le(sector, 44, 2)
        putUInt16Le(sector, 48, 1)
        putUInt16Le(sector, 50, 6)
        sector[64] = 0x80.toByte()
        sector[66] = 0x29
        putUInt32Le(sector, 67, serial)
        putAscii(sector, 71, normalizeLabel(label))
        putAscii(sector, 82, "FAT32   ")
        sector[510] = 0x55
        sector[511] = 0xAA.toByte()
        return sector
    }

    private fun createFsInfoSector(blockSize: Int, clusterCount: Long): ByteArray {
        val sector = ByteArray(blockSize)
        putUInt32Le(sector, 0, 0x41615252L)
        putUInt32Le(sector, 484, 0x61417272L)
        putUInt32Le(sector, 488, clusterCount - 1L)
        putUInt32Le(sector, 492, 3L)
        putUInt32Le(sector, 508, 0xAA550000L)
        return sector
    }

    private fun normalizeLabel(value: String): String {
        val cleaned = value.trim().uppercase(Locale.US)
            .map { if (it in 'A'..'Z' || it in '0'..'9' || it in "!#$%&'()-@^_`{}~") it else '_' }
            .joinToString("")
            .take(11)
        return (cleaned.ifEmpty { "KIXUSB" }).padEnd(11, ' ')
    }

    private fun uuidToGptBytes(uuid: UUID): ByteArray {
        val bytes = ByteArray(16)
        putUInt32Le(bytes, 0, (uuid.mostSignificantBits ushr 32) and 0xFFFFFFFFL)
        putUInt16Le(bytes, 4, ((uuid.mostSignificantBits ushr 16) and 0xFFFF).toInt())
        putUInt16Le(bytes, 6, (uuid.mostSignificantBits and 0xFFFF).toInt())
        for (i in 0 until 8) {
            bytes[8 + i] = ((uuid.leastSignificantBits ushr ((7 - i) * 8)) and 0xFF).toByte()
        }
        return bytes
    }

    private fun crc32(data: ByteArray): Long {
        val crc = CRC32()
        crc.update(data)
        return crc.value
    }

    private fun ceilDiv(value: Long, divisor: Long): Long =
        value / divisor + if (value % divisor == 0L) 0L else 1L

    private fun putAscii(target: ByteArray, offset: Int, value: String) {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        System.arraycopy(bytes, 0, target, offset, min(bytes.size, target.size - offset))
    }

    private fun putUInt16Le(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putUInt32Le(target: ByteArray, offset: Int, value: Long) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun putUInt64Le(target: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            target[offset + i] = ((value ushr (i * 8)) and 0xFF).toByte()
        }
    }
}
