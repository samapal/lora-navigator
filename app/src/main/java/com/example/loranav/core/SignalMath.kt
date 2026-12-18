package com.example.loranav.core

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * Истинная мощность сигнала S из RSSI+SNR.
 * RSSI у SX1262 = сигнал+шум в полосе, поэтому ниже шумового пола сырой RSSI
 * «застревает» на полу, а S продолжает падать вместе с SNR.
 *
 * Гладкая формула НЕ требует знания пола (он сокращается) — это её преимущество
 * перед кусочным max()/min(): непрерывна на кроссовере сигнал≈шум.
 *   S = RSSI − 10·log10(1 + 10^(−SNR/10))
 * Пол из BW нужен для PDR/чувствительности и sanity-клампа, не для самой S.
 */
object SignalMath {

    /** Тепловой шум + NF приёмника: N = −174 + 10·log10(BW_Hz) + NF. */
    fun noiseFloorDbm(bwHz: Double, nfDb: Double = 6.0): Double =
        -174.0 + 10.0 * log10(bwHz) + nfDb

    /** Чувствительность ≈ пол + лимит демодуляции SF (SF11 ≈ −17.5 дБ). */
    fun sensitivityDbm(bwHz: Double, snrLimitDb: Double, nfDb: Double = 6.0): Double =
        noiseFloorDbm(bwHz, nfDb) + snrLimitDb

    /**
     * @param snrFloorDb лимит демодуляции пресета (LONG_FAST SF11/BW250 ≈ −17.5);
     *        ниже него пакетов не бывает — клампим, чтобы S не уходила в −∞.
     */
    fun trueSignalDbm(rssiDb: Int, snrDb: Double?, snrFloorDb: Double = -17.5): Double {
        if (snrDb == null) return rssiDb.toDouble()
        val s = max(snrDb, snrFloorDb)
        return rssiDb - 10.0 * log10(1.0 + 10.0.pow(-s / 10.0))
    }

    /** Пресеты Meshtastic: (BW_Hz, SNR-лимит дБ). */
    val LONG_FAST = 250_000.0 to -17.5
    val MEDIUM_FAST = 250_000.0 to -12.5
    val SHORT_FAST = 250_000.0 to -7.5
}