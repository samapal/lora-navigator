package com.example.lora_navigator

import com.example.loranav.core.SignalMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalMathTest {
    @Test fun `S below floor falls as SNR falls`() {
        // у пола RSSI застрял на −114; S должна падать с SNR
        val s0 = SignalMath.trueSignalDbm(-114, 0.0)
        val sM10 = SignalMath.trueSignalDbm(-114, -10.0)
        val sM17 = SignalMath.trueSignalDbm(-114, -17.5)
        assertTrue(sM10 < s0); assertTrue(sM17 < sM10)
        assertEquals(-114.0 - 3.0, s0, 0.1)          // SNR=0 → −3 дБ
        assertEquals(-131.6, sM17, 0.3)              // ≈ чувствительность SF11/BW250
    }
    @Test fun `S approx RSSI at high SNR`() {
        assertEquals(-90.0, SignalMath.trueSignalDbm(-90, 15.0), 0.2)
    }
    @Test fun `noise floor from BW`() {
        assertEquals(-114.0, SignalMath.noiseFloorDbm(250_000.0), 0.5)
        assertEquals(-117.0, SignalMath.noiseFloorDbm(125_000.0), 0.5)
    }
    @Test fun `snr clamped at modem limit`() {
        assertEquals(SignalMath.trueSignalDbm(-114, -17.5),
                     SignalMath.trueSignalDbm(-114, -40.0), 1e-9)
    }
}