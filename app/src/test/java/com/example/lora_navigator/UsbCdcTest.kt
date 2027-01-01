package com.example.lora_navigator

import com.example.loranav.core.isCdcAcmComposite
import com.example.loranav.core.wasUsbSession
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbCdcTest {
    @Test
    fun compositeYes() {
        assertTrue(isCdcAcmComposite(listOf(2 to 2, 10 to 0)))
    }

    @Test
    fun dataOnly() {
        assertFalse(isCdcAcmComposite(listOf(10 to 0)))
    }

    @Test
    fun controlOnly() {
        assertFalse(isCdcAcmComposite(listOf(2 to 2)))
    }

    // ── v5.8.2 WP-3: wasUsbSession — guard идемпотентности handleUsbDetach ──

    @Test
    fun wasUsbSessionTrueForUsbLabel() {
        assertTrue(wasUsbSession(null, "USB /dev/ttyUSB0"))
        assertTrue(wasUsbSession("USB", null))
    }

    @Test
    fun wasUsbSessionFalseForNulls() {
        assertFalse(wasUsbSession(null, null))
        assertFalse(wasUsbSession("BLE", "BLE AA:BB:CC:DD:EE:FF"))
    }
}
