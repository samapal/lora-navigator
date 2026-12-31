package com.example.loranav.core

/** True for a USB CDC ACM control interface (2/2) plus a CDC data interface (class 10). */
fun isCdcAcmComposite(interfaces: List<Pair<Int, Int>>): Boolean =
    interfaces.contains(2 to 2) && interfaces.any { it.first == 10 }
