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

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedLogicalSectorSize() {
        UsbFormatter.calculateLayout(64L * 1024L, 16384, UsbPartitionScheme.GPT)
    }
}
