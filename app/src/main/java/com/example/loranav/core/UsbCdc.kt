package com.example.loranav.core

/** True for a USB CDC ACM control interface (2/2) plus a CDC data interface (class 10). */
fun isCdcAcmComposite(interfaces: List<Pair<Int, Int>>): Boolean =
    interfaces.contains(2 to 2) && interfaces.any { it.first == 10 }

/** Enumerated USB device used by startup transport selection. */
data class UsbCandidate(
    val name: String,
    val vendorId: Int,
    val interfaces: List<Pair<Int, Int>>,
)

/** Prefer a known Meshtastic VID or a CDC/ACM composite device at startup. */
fun pickStartupUsb(devices: List<UsbCandidate>): UsbCandidate? =
    devices.firstOrNull {
        it.vendorId == 9114 || it.vendorId == 12346 || isCdcAcmComposite(it.interfaces)
    }

/**
 * v5.8.1 2.4: при USB-локе проверям, устройство ли ещё в enum. Пусто —
 * лок мёртв: сбрасываем его и разрешаем BLE-поиск autoConnectBonded.
 * Pure: true = «USB пропал, лок сбрасываем».
 */
fun isUsbLockStale(manualLockIsUsb: Boolean, devices: List<UsbCandidate>): Boolean =
    manualLockIsUsb && pickStartupUsb(devices) == null

/**
 * v5.8.1 S3: сессионный транспорт — USB? По сессионной метке ИЛИ live-статусу
 * с меткой «USB …». Pure-ядро handleUsbDetach для JVM-теста.
 */
fun wasUsbSession(sessionTransport: String?, connectedLabel: String?): Boolean =
    sessionTransport == "USB" || connectedLabel?.startsWith("USB ") == true

/**
 * Дебаунс повторного ATTACH одного и того же устройства (U1: один attach
 * приходит и intent-filter'ом в Activity, и usbAttachReceiver в сервисе).
 * true — подавлен (последний принятый attach был < windowMs назад).
 * Pure: `lastMs == null` (первый attach) → не подавлен.
 */
fun isUsbAttachDebounced(lastMs: Long?, nowMs: Long, windowMs: Long): Boolean =
    lastMs != null && nowMs - lastMs < windowMs
