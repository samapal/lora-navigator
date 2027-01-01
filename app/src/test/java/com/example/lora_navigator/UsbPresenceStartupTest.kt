package com.example.lora_navigator

import com.example.loranav.core.UsbCandidate
import com.example.loranav.core.pickStartupUsb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsbPresenceStartupTest {

    @Test
    fun `T114 composite is selected at startup`() {
        // T114: CDC ACM composite (control 2/2 + data class 10).
        val candidate = UsbCandidate("usb-1", 1234, listOf(2 to 2, 10 to 0))
        assertEquals(candidate, pickStartupUsb(listOf(candidate)))
    }

    @Test
    fun `known vendor is selected at startup`() {
        val candidate = UsbCandidate("usb-v4", 12346, emptyList())
        assertEquals(candidate, pickStartupUsb(listOf(candidate)))
    }

    @Test
    fun `empty device list selects nothing`() {
        assertNull(pickStartupUsb(emptyList()))
    }
}
