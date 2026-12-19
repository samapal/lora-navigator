package com.example.loranav.core

import kotlin.math.max
import kotlin.math.pow
import kotlin.math.cos

/**
 * Валидация координат маяка и расчёт априорной сигмы (по TZ Qwen §2.2/§2.3).
 *
 * Не доверяем Position без проверки:
 *  - time == 0 → GPS маяка не поймал фиксацию вообще;
 *  - location_source != LOCAL → чужие координаты (MQTT/Locator/вручную) → только RSSI-режим;
 *  - age > MAX_USABLE_AGE_S → маяк мог уехать;
 *  - sats 1..3 → реально мало спутников (фикции нет);
 *  - sats == 0 → прошивка не отдаёт sats_in_view: доверяем time+LOCAL, σ=35 м;
 *  - precision_bits режет координату (приватность) → σ раздувается.
 */
class BeaconTracker {

    data class BeaconFix(
        val lat: Double,
        val lon: Double,
        val sigmaM: Double,
        val ageS: Double,
        val sats: Int,
        /** Момент принятия фикса, мс (для пересчёта возраста). */
        val acceptedAtMs: Long,
    )

    var lastFix: BeaconFix? = null
        private set

    /** Причина последнего отказа принять позицию (для UI/отладки). */
    var lastRejectReason: String? = null
        private set

    /** Источник координат последнего принятого фикса (для диагностики UI). */
    var lastPositionSource: String? = null
        private set

    fun accept(pos: MeshPosition, nowMs: Long = System.currentTimeMillis()): BeaconFix? {
        if (pos.timeSec <= 0L) {
            lastRejectReason = "GPS маяка без фиксации (time=0)"
            return null
        }
        if (pos.source != LocSource.LOCAL) {
            lastRejectReason = "Позиция не от LOCAL GNSS маяка (source=$pos.source)"
            return null
        }
        if (pos.lat == 0.0 && pos.lon == 0.0 || absOutliers(pos)) {
            lastRejectReason = "Координаты вне допустимого диапазона"
            return null
        }
        val nowSec = nowMs / 1000L
        // Часы маяка: без GNSS-фиксации time — время загрузки/мусорный epoch.
        // Старый код клал будущий epoch в ageS = max(0, …) = 0 и принимал
        // «свежий» фикс, хотя на экране Meshtastic «no sats, no gps clock».
        val futureS = pos.timeSec - nowSec
        if (futureS > CLOCK_SKEW_TOLERANCE_S) {
            lastRejectReason = "Часы маяка впереди на ${futureS}s — нет GNSS-часов, координатам не верим"
            return null
        }
        val ageS = max(0.0, (nowSec - pos.timeSec).toDouble())
        // G3.2: допуск расширен до MAX_USABLE_AGE_S — позиция 120–300 с годна
        // с плавной деградацией σ; раньше accept отрезал на 120 с и ветка
        // stale в beaconSigmaM была мёртвой (множитель всегда 1.0).
        if (ageS > MAX_USABLE_AGE_S) {
            lastRejectReason = "Позиция протухла (${ageS.toInt()} с)"
            return null
        }
        val sigma = beaconSigmaM(pos, ageS)
        if (sigma.isInfinite()) {
            lastRejectReason = "Спутников мало (sats=${pos.sats}) — RSSI-режим"
            return null
        }
        lastFix = BeaconFix(pos.lat, pos.lon, sigma, ageS, pos.sats, nowMs)
        lastPositionSource = pos.source.name
        lastRejectReason = null
        return lastFix
    }

    /** Текущий фикс с учётом устаревания; null, если age > MAX_USABLE_AGE_S. */
    fun currentFix(nowMs: Long = System.currentTimeMillis()): BeaconFix? {
        val f = lastFix ?: return null
        val age = (nowMs - f.acceptedAtMs) / 1000.0 + f.ageS
        return if (age > MAX_USABLE_AGE_S) null else f.copy(ageS = age)
    }

    /** При выборе другого узла история маяка сбрасывается. */
    fun reset() { lastFix = null; lastRejectReason = null; lastPositionSource = null }

    /**
     * Отклонить только что принятый фикс внешней кросс-валидацией
     * (например, по непротиворечивости с измеренным RSSI).
     */
    fun rejectCurrent(reason: String) {
        lastFix = null
        lastRejectReason = reason
    }

    private fun absOutliers(p: MeshPosition): Boolean =
        p.lat !in -90.0..90.0 || p.lon !in -180.0..180.0

    companion object {
        /** «Свежая» позиция, с: старше — плавная деградация σ (стale-множитель). */
        const val MAX_AGE_S = 120.0

        /** Позиция годна с деградацией σ до этого возраста, с; дальше — отказ. */
        const val MAX_USABLE_AGE_S = 300.0

        /** Допуск расхождения часов маяка и телефона, сек (часы без GPS-фиксации). */
        const val CLOCK_SKEW_TOLERANCE_S = 300L

        /**
         * Координатная неопределённость маяка, м — из полей Position.
         * ∞ = фиксации нет → чистый RSSI-режим.
         *
         * G3.1: sats == 0 больше НЕ ∞ — многие прошивки не заполняют
         * sats_in_view при реальном локе; доверяем time+LOCAL, σ=35 м.
         * sats 1..3 — реально мало, отказ.
         */
        fun beaconSigmaM(p: MeshPosition, ageS: Double): Double {
            val base = when {
                p.sats >= 9 -> 6.0
                p.sats >= 6 -> 15.0
                p.sats >= 4 -> 45.0
                p.sats == 0 -> 35.0     // прошивка не отдаёт sats: доверяем time+LOCAL
                else -> Double.POSITIVE_INFINITY   // 1..3 — реально мало
            }
            // Пространственная приватность: precision_bits маскирует координату
            val priv = if (p.precisionBits in 1..30) privacySigmaM(p.precisionBits, p.lat) else 0.0
            // G3.2: плавная деградация вместо мёртвой ветки — accept уже
            // пропускает ageS ≤ MAX_USABLE_AGE_S, старое условие
            // ageS > MAX_AGE_S внутри давало множитель всегда 1.0.
            val stale = 1.0 + (ageS / MAX_AGE_S).coerceAtMost(3.0)
            if (base.isInfinite()) return Double.POSITIVE_INFINITY
            return (base * stale + priv)
        }

        /**
         * G3.3: метры маскировки при precision_bits — корректная формула
         * приватности Meshtastic: координата квантуется сеткой 2^(31−bits)
         * градусов по долготе; σ приватности = половина ячейки в метрах
         * на данной широте. Старая 85·ceil(2^(31−bits)/8192) давала плоские
         * 85 м для bits ≥ 20 и завышала для 31.
         * bits=16 → ячейка 2^15/2^32° ≈ 0.0076° → σ≈300 м; bits=31 → ≈0.
         */
        private fun privacySigmaM(bits: Int, lat: Double): Double =
            (40_075_000.0 * cos(Math.toRadians(lat)) / 2.0.pow(bits)) / 2.0
    }
}