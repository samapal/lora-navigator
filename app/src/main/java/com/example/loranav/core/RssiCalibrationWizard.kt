package com.example.loranav.core

import kotlin.math.log10

/**
 * Мастер полевой калибровки модели RSSI: пользователь проходит точки
 * 10/30/100 м от маяка, на каждой нажимает кнопку (накопление 5 замеров),
 * после чего регрессия RSSI vs log10(d) (МНК) даёт (rssi1m, n, σ_r).
 *
 * Модель: rssi = rssi1m − 10·n·log10(d) — линейная по x = log10(d):
 *   rssi = A + B·x, где B = −10·n, A = rssi1m.
 *
 * Пока калибровка не сделана, Δ-тест ложно обвиняет GPS маяка
 * (rssi1m = −30 — заглушка; Фриис для 22 dBm + 2×2 dBi даёт ближе к −5…−20),
 * и приложение сваливается из GO_TO в градиент без причины.
 *
 * Чистая математика — тестируется без Android.
 */
object RssiCalibrationWizard {

    /** Один замер на точке (усредняется внутри точки). */
    data class Point(val distM: Double, val rssiDb: Double)

    data class Fit(val rssi1m: Double, val n: Double, val sigmaR: Double) {
        /** Проверка правдоподобности: n должен быть в физичном диапазоне. */
        val plausible: Boolean get() = n in 1.5..6.0
    }

    /** Точки тест-плана: 10/30/100 м (расширенный план — 300/800 м). */
    val PLAN_DISTANCES_M = doubleArrayOf(10.0, 30.0, 100.0, 300.0, 800.0)

    /** Минимум замеров на точку, пока не набрано. */
    const val MIN_SAMPLES_PER_POINT = 3

    /**
     * МНК-регрессия: по точкам (distM, rssi) → Fit.
     * null, если разных расстояний < 2 (одна точка — прямую не построить).
     */
    fun fit(points: List<Point>): Fit? {
        val distinct = points.map { it.distM }.distinct()
        if (distinct.size < 2) return null
        // x = log10(d); регрессия rssi = A + B·x по всем замерам
        var n = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for (p in points) {
            if (p.distM < 1.0) continue // log10 < 1 неинформативен (насыщение)
            val x = log10(p.distM)
            n++; sx += x; sy += p.rssiDb; sxx += x * x; sxy += x * p.rssiDb
        }
        if (n < 4) return null
        val denom = n * sxx - sx * sx
        if (denom == 0.0) return null
        val b = (n * sxy - sx * sy) / denom          // наклон = −10·n
        val a = (sy - b * sx) / n                     // rssi1m
        // Остаточное σ
        var ss = 0.0
        for (p in points) {
            if (p.distM < 1.0) continue
            val pred = a + b * log10(p.distM)
            ss += (p.rssiDb - pred) * (p.rssiDb - pred)
        }
        val dof = (n - 2.0).coerceAtLeast(1.0)
        val sigma = kotlin.math.sqrt(ss / dof)
        return Fit(
            rssi1m = a,
            n = (-b / 10.0).coerceIn(1.0, 8.0),
            sigmaR = sigma.coerceIn(1.0, 15.0),
        )
    }
}