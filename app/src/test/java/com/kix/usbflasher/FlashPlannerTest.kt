package com.kix.usbflasher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashPlannerTest {
    @Test
    fun commonSectorSizesStayWithinTheFixedMemoryBudget() {
        val cases = listOf(512, 1024, 2048, 4096, 8192, 16384)
        for (sectorSize in cases) {
            val blocks = FlashPlanner.maxBlocksPerTransfer(sectorSize)
            val transferBytes = FlashPlanner.transferSize(blocks, sectorSize)
            assertTrue("transfer for $sectorSize-byte sectors exceeded 16 KiB", transferBytes <= 16 * 1024)
            assertTrue(transferBytes > 0)
        }
    }

    @Test
    fun standard512ByteSectorsUse32BlocksPerChunk() {
        assertEquals(32, FlashPlanner.maxBlocksPerTransfer(512))
        assertEquals(16 * 1024, FlashPlanner.transferSize(32, 512))
    }

    @Test
    fun calculatesPartialFinalSectorWithoutOverflow() {
        assertEquals(1L, FlashPlanner.blocksNeeded(1L, 512, 1L))
        assertEquals(2L, FlashPlanner.blocksNeeded(513L, 512, 2L))
        assertEquals(3L, FlashPlanner.blocksNeeded(1025L, 512, 3L))
    }

    @Test
    fun largeImageArithmeticDoesNotOverflow() {
        val blocks = FlashPlanner.blocksNeeded(Long.MAX_VALUE, 512, Long.MAX_VALUE)
        assertTrue(blocks > 0L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAnImageLargerThanTheDrive() {
        FlashPlanner.blocksNeeded(1025L, 512, 2L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedLargeSectors() {
        FlashPlanner.maxBlocksPerTransfer(32768)
    }

    @Test
    fun progressIsBoundedAndHandlesLargeValues() {
        assertEquals(0, FlashPlanner.progressPercent(0L, 100L))
        assertEquals(50, FlashPlanner.progressPercent(Long.MAX_VALUE / 2L, Long.MAX_VALUE))
        assertEquals(100, FlashPlanner.progressPercent(Long.MAX_VALUE, Long.MAX_VALUE))
    }
}
