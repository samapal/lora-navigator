package com.example.lora_navigator

import com.example.loranav.core.isCdcAcmComposite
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
}
