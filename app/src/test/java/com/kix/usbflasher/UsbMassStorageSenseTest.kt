package com.kix.usbflasher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbMassStorageSenseTest {
    @Test
    fun fixedFormatSenseRecognizesUnsupportedCommand() {
        val sense = ByteArray(18).apply {
            this[0] = 0x70
            this[2] = 0x05
            this[7] = 0x0A
            this[12] = 0x20
            this[13] = 0x00
        }

        assertTrue(UsbMassStorage.isUnsupportedSynchronizeCacheSense(sense))
    }

    @Test
    fun descriptorFormatSenseRecognizesUnsupportedField() {
        val sense = byteArrayOf(0x72, 0x05, 0x24, 0x00)

        assertTrue(UsbMassStorage.isUnsupportedSynchronizeCacheSense(sense))
    }

    @Test
    fun unrelatedScsiErrorsAreNotIgnored() {
        val mediumError = ByteArray(18).apply {
            this[0] = 0x70
            this[2] = 0x03
            this[12] = 0x11
        }
        val unrelatedIllegalRequest = ByteArray(18).apply {
            this[0] = 0x70
            this[2] = 0x05
            this[12] = 0x11
        }

        assertFalse(UsbMassStorage.isUnsupportedSynchronizeCacheSense(mediumError))
        assertFalse(UsbMassStorage.isUnsupportedSynchronizeCacheSense(unrelatedIllegalRequest))
    }

    @Test
    fun malformedSenseDataIsNotTreatedAsUnsupported() {
        assertFalse(UsbMassStorage.isUnsupportedSynchronizeCacheSense(byteArrayOf(0x70, 0x00)))
        assertFalse(UsbMassStorage.isUnsupportedSynchronizeCacheSense(byteArrayOf(0x72, 0x05, 0x20)))
    }
}
