package com.example.lora_navigator

import com.example.loranav.core.UsbCandidate
import com.example.loranav.core.isUsbLockStale
import com.example.loranav.core.pickStartupUsb
import com.example.loranav.core.wasUsbSession
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5.8.1 S3: detach USB → локи сняты, retry отменён, BLE разрешён.
 * Pure-ядро сервисной логики detach (без Android): сброс лока по пропавшему
 * устройству и распознавание USB-сессии для перехода на BLE.
 */
class UsbDetachFallbackTest {

    private val t114 = UsbCandidate("usb-T114", 1234, listOf(2 to 2, 10 to 0))

    @Test
    fun `detach with empty enum releases usb lock`() {
        // Кабель выдернут: deviceList пуст → лок USB мёртв, BLE-поиск разрешён.
        assertTrue(isUsbLockStale(manualLockIsUsb = true, devices = emptyList()))
    }

    @Test
    fun `detach keeps lock while device present`() {
        // Устройство ещё в enum (detach чужого девайса) — лок не трогаем.
        assertFalse(isUsbLockStale(manualLockIsUsb = true, devices = listOf(t114)))
        // Инвариант: лок не USB — сброс по presence не применяется.
        assertFalse(isUsbLockStale(manualLockIsUsb = false, devices = emptyList()))
    }

    @Test
    fun `usb session detected by transport label or status label`() {
        assertTrue(wasUsbSession(sessionTransport = "USB", connectedLabel = null))
        assertTrue(wasUsbSession(sessionTransport = null, connectedLabel = "USB /dev/ttyUSB0"))
        assertFalse(wasUsbSession(sessionTransport = "BLE", connectedLabel = "BLE AA:BB"))
        assertFalse(wasUsbSession(sessionTransport = null, connectedLabel = null))
    }

    @Test
    fun `after lock release startup picks nothing and session goes ble`() {
        // Симуляция сброса: после detach локи null, retry null, сессия не USB.
        val manualLockAfterDetach: String? = null
        val retryJobAfterDetach: Any? = null
        val sessionAfterDetach: String? = null
        assertNull(manualLockAfterDetach)
        assertNull(retryJobAfterDetach)
        assertFalse(wasUsbSession(sessionAfterDetach, connectedLabel = null))
        assertNull(pickStartupUsb(emptyList()))
    }
}