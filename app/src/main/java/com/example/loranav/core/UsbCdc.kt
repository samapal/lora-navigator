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
