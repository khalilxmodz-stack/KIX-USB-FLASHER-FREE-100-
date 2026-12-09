package com.kix.usbflasher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbFormatterTest {
    @Test
    fun mbrLayoutUsesAlignedPartitionAnd32BitAddressableSize() {
        val layout = UsbFormatter.calculateLayout(64L * 1024L * 1024L, 512, UsbPartitionScheme.MBR)
        assertEquals(2048L, layout.partitionStart)
        assertTrue(layout.partitionBlocks <= 0xFFFFFFFFL)
        assertTrue(layout.clusterCount >= 65525L)
    }

    @Test
    fun gptLayoutReservesPrimaryAndBackupMetadata() {
        val total = 64L * 1024L * 1024L
        val layout = UsbFormatter.calculateLayout(total, 512, UsbPartitionScheme.GPT)
        assertEquals(2048L, layout.partitionStart)
        assertEquals(total - 33L, layout.partitionStart + layout.partitionBlocks)
        assertTrue(layout.backupEntriesLba > layout.partitionStart + layout.partitionBlocks - 1L)
        assertTrue(layout.clusterCount >= 65525L)
    }

    @Test
    fun allocationUnitSizesProduceValidPowerOfTwoSectorCounts() {
        val total = 32L * 1024L * 1024L
        assertTrue(UsbFormatter.calculateLayout(total, 512, UsbPartitionScheme.MBR, 0).sectorsPerCluster > 0)
        assertEquals(8, UsbFormatter.calculateLayout(total, 512, UsbPartitionScheme.MBR, 4096).sectorsPerCluster)
        assertEquals(64, UsbFormatter.calculateLayout(total, 512, UsbPartitionScheme.MBR, 32768).sectorsPerCluster)
    }

    @Test
    fun legacyBiosProfileAlwaysUsesMbr() {
        assertEquals(
            UsbPartitionScheme.MBR,
            UsbBootTarget.LEGACY_BIOS.resolveScheme(UsbPartitionScheme.GPT)
        )
    }

    @Test
    fun uefiProfileAlwaysUsesGptAndEspPartitionType() {
        assertEquals(
            UsbPartitionScheme.GPT,
            UsbBootTarget.UEFI.resolveScheme(UsbPartitionScheme.MBR)
        )
        assertEquals(
            "C12A7328-F81F-11D2-BA4B-00A0C93EC93B",
            UsbBootTarget.UEFI.gptPartitionTypeGuid()
        )
    }

    @Test
    fun dataOnlyProfileKeepsSelectedSchemeAndBasicDataType() {
        assertEquals(
            UsbPartitionScheme.GPT,
            UsbBootTarget.DATA_ONLY.resolveScheme(UsbPartitionScheme.GPT)
        )
        assertEquals(
            "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7",
            UsbBootTarget.DATA_ONLY.gptPartitionTypeGuid()
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedLogicalSectorSize() {
        UsbFormatter.calculateLayout(64L * 1024L, 16384, UsbPartitionScheme.GPT)
    }
}
