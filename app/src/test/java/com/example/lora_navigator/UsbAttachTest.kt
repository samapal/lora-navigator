package com.example.lora_navigator

import com.example.loranav.core.isUsbAttachDebounced
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbAttachTest {

    private val windowMs = 3_000L

    @Test
    fun debounceInsideWindow() {
        assertTrue(isUsbAttachDebounced(lastMs = 1_000L, nowMs = 3_999L, windowMs = windowMs))
    }

    @Test
    fun debounceOnBoundaryIsNotDebounced() {
        // nowMs - lastMs == windowMs — окно истекло, attach принимается.
        assertFalse(isUsbAttachDebounced(lastMs = 1_000L, nowMs = 4_000L, windowMs = windowMs))
    }

    @Test
    fun debounceOutsideWindow() {
        assertFalse(isUsbAttachDebounced(lastMs = 1_000L, nowMs = 10_000L, windowMs = windowMs))
    }

    @Test
    fun debounceFirstAttachIsNotDebounced() {
        assertFalse(isUsbAttachDebounced(lastMs = null, nowMs = 1_000L, windowMs = windowMs))
    }
}
