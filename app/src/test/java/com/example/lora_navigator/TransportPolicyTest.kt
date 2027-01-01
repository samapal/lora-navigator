package com.example.lora_navigator

import com.example.loranav.core.TransportPolicy
import com.example.loranav.core.TransportPolicy.Action
import com.example.loranav.core.TransportPolicy.Transport
import org.junit.Assert.assertEquals
import org.junit.Test

class TransportPolicyTest {

    private fun decide(
        statusConnected: Boolean,
        lock: Transport? = null,
        hardLock: Boolean = false,
        retryCount: Int = 0,
        otherAttached: Boolean = false,
        otherEnumerated: Boolean = false,
    ) = TransportPolicy.transportDecision(
        statusConnected, lock, hardLock, retryCount, otherAttached, otherEnumerated,
    )

    @Test
    fun `connected plus other attached proposes switch, never connects`() {
        // Линк по BLE, USB воткнут → ТОЛЬКО предложение перейти на USB.
        assertEquals(
            Action.TOAST_AVAILABLE(Transport.USB),
            decide(statusConnected = true, lock = Transport.BLE, otherAttached = true),
        )
        assertEquals(
            Action.TOAST_AVAILABLE(Transport.BLE),
            decide(statusConnected = true, lock = Transport.USB, otherAttached = true),
        )
    }

    @Test
    fun `connected without other attached does nothing`() {
        assertEquals(
            Action.NONE,
            decide(statusConnected = true, lock = Transport.BLE, otherAttached = false),
        )
    }

    @Test
    fun `disconnected hard lock retry while enumerated and under limit`() {
        // retry 0..2 → RETRY_SAME; hard-lock не даёт уводить на другой транспорт.
        for (n in 0 until 3) {
            assertEquals(
                "retryCount=$n",
                Action.RETRY_SAME,
                decide(
                    statusConnected = false, lock = Transport.USB,
                    hardLock = true, retryCount = n,
                    otherAttached = true, otherEnumerated = true,
                ),
            )
        }
    }

    @Test
    fun `retry exhausted then NONE`() {
        // retry исчерпан (== MAX) → NONE; оператор разберётся сам.
        assertEquals(
            Action.NONE,
            decide(
                statusConnected = false, lock = Transport.USB, hardLock = true,
                retryCount = TransportPolicy.MAX_RETRY_SAME,
                otherAttached = true, otherEnumerated = true,
            ),
        )
    }

    @Test
    fun `disconnected soft lock leaves operator alone`() {
        assertEquals(
            Action.NONE,
            decide(
                statusConnected = false, lock = Transport.BLE, hardLock = false,
                otherAttached = true, otherEnumerated = true,
            ),
        )
    }

    @Test
    fun `no lock and other attached proposes available transport`() {
        // Стартовая ситуация: лока нет, USB воткнут → предлагаем USB.
        assertEquals(
            Action.TOAST_AVAILABLE(Transport.USB),
            decide(
                statusConnected = false, lock = null,
                otherAttached = true, otherEnumerated = true,
            ),
        )
    }

    @Test
    fun `nothing happening does nothing`() {
        assertEquals(
            Action.NONE,
            decide(statusConnected = false, lock = null, otherAttached = false),
        )
    }

    // ── v5.8.1 S3: usbDetachAction (добавление, существующие кейсы не меняем) ──

    @Test
    fun `usb detach with usb lock and bonded ble switches atomically`() {
        assertEquals(
            Action.ATOMIC_SWITCH(Transport.BLE),
            TransportPolicy.usbDetachAction(hadUsbLock = true, bleBonded = true),
        )
    }

    @Test
    fun `usb detach with usb lock but no bonded ble does nothing`() {
        assertEquals(
            Action.NONE,
            TransportPolicy.usbDetachAction(hadUsbLock = true, bleBonded = false),
        )
    }

    // ── v5.8.2: bleRadioDiagnostic (добавление, существующие кейсы не меняем) ──

    @Test
    fun `bt radio diagnostic enabled returns null`() {
        assertEquals(null, TransportPolicy.bleRadioDiagnostic(adapterEnabled = true, bondedCount = 0))
        assertEquals(null, TransportPolicy.bleRadioDiagnostic(adapterEnabled = true, bondedCount = 2))
    }

    @Test
    fun `bt radio diagnostic off with bonded nodes mentions autopickup`() {
        assertEquals(
            "Bluetooth выключен (авиарежим?) — включите радио: автоподключение BLE продолжится само",
            TransportPolicy.bleRadioDiagnostic(adapterEnabled = false, bondedCount = 1),
        )
    }

    @Test
    fun `bt radio diagnostic off without bonded nodes is short`() {
        assertEquals(
            "Bluetooth выключен — включите радио для BLE",
            TransportPolicy.bleRadioDiagnostic(adapterEnabled = false, bondedCount = 0),
        )
    }

    // ── USB attach: usbAttachAction (добавление, существующие кейсы не меняем) ──

    @Test
    fun `usb attach with permission connects`() {
        assertEquals(
            TransportPolicy.UsbAttachDecision.CONNECT_USB,
            TransportPolicy.usbAttachAction(
                isCandidate = true, hasPermission = true,
                alreadyUsbConnected = false, switchInProgress = false,
            ),
        )
        // Живой BLE-линк — тоже CONNECT_USB (switchToUsb решит атомарность).
        assertEquals(
            TransportPolicy.UsbAttachDecision.CONNECT_USB,
            TransportPolicy.usbAttachAction(
                isCandidate = true, hasPermission = true,
                alreadyUsbConnected = false, switchInProgress = false,
            ),
        )
    }

    @Test
    fun `usb attach without permission requests permission`() {
        assertEquals(
            TransportPolicy.UsbAttachDecision.REQUEST_PERMISSION,
            TransportPolicy.usbAttachAction(
                isCandidate = true, hasPermission = false,
                alreadyUsbConnected = false, switchInProgress = false,
            ),
        )
    }

    @Test
    fun `usb attach ignored when already usb connected or switching or not candidate`() {
        assertEquals(
            TransportPolicy.UsbAttachDecision.IGNORE,
            TransportPolicy.usbAttachAction(
                isCandidate = true, hasPermission = true,
                alreadyUsbConnected = true, switchInProgress = false,
            ),
        )
        assertEquals(
            TransportPolicy.UsbAttachDecision.IGNORE,
            TransportPolicy.usbAttachAction(
                isCandidate = true, hasPermission = true,
                alreadyUsbConnected = false, switchInProgress = true,
            ),
        )
        assertEquals(
            TransportPolicy.UsbAttachDecision.IGNORE,
            TransportPolicy.usbAttachAction(
                isCandidate = false, hasPermission = true,
                alreadyUsbConnected = false, switchInProgress = false,
            ),
        )
    }

    @Test
    fun `usb detach without usb lock does nothing`() {
        assertEquals(
            Action.NONE,
            TransportPolicy.usbDetachAction(hadUsbLock = false, bleBonded = true),
        )
    }
}