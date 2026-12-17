package org.openfiido.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openfiido.android.ble.BikeNames
import org.openfiido.android.data.AutoConnect

class NamesTest {
    @Test fun bikeNames() {
        assertTrue(BikeNames.isBike("Fiido_T2"))
        assertTrue(BikeNames.isBike("Fiido_C11"))
        assertFalse(BikeNames.isBike("Fiido_S3"))
        assertFalse(BikeNames.isBike("FIIDO_S3"))
        assertFalse(BikeNames.isBike(null))
        assertFalse(BikeNames.isBike("Headphones"))
        assertFalse(BikeNames.isBike("xFiido_T2"))
    }

    @Test fun autoConnectOncePerScanOnSameAddressAndName() {
        val a = AutoConnect("AA:BB", "Fiido_T2")
        assertFalse(a.shouldConnect("AA:BB", "Fiido_X"))
        assertFalse(a.shouldConnect("CC:DD", "Fiido_T2"))
        assertTrue(a.shouldConnect("AA:BB", "Fiido_T2"))
        assertFalse(a.shouldConnect("AA:BB", "Fiido_T2"))
        assertFalse(AutoConnect(null, null).shouldConnect("AA:BB", "Fiido_T2"))
    }
}
