package com.example.loranav.core

import kotlin.math.abs

/**
 * Пеленг «телом-экраном» (360°): пользователь прижимает пеленгатор к груди
 * и медленно вращается; тело гасит сигнал со спины на 8–15 дБ, компас даёт азимут.
 *
 * Сэмплы (азимут, RSSI) косятся в 15°-бины, после покрытия ≥ MIN_COVERAGE_DEG
 * (или по команде finish) ищется пик — азимут на цель.
 */
class Scan360 {

    enum class Phase { IDLE, RUNNING, DONE }

    data class Result(
        val bearingDeg: Double,
        /** 0..1: насколько пик выражен относительно соседних секторов. */
        val confidence: Double,
        val samples: Int,
        val coverageDeg: Double,
    )

    var phase: Phase = Phase.IDLE
        private set

    /** Угол, пройденный при вращении (сумма модулей покртых дуг), градусы. */
    var progressDeg: Double = 0.0
        private set

    var result: Result? = null
        private set

    private val bins = DoubleArray(BIN_COUNT)
    private val binHits = IntArray(BIN_COUNT)
    private var lastHeading: Double? = null

    fun start() {
        phase = Phase.RUNNING
        progressDeg = 0.0
        result = null
        bins.fill(0.0); binHits.fill(0)
        lastHeading = null
    }

    fun cancel() {
        phase = Phase.IDLE
        result = null
    }

    /**
     * Добавить замер. headingDeg — азимут телефона (компас), rssiDb — сырой rx_rssi пакета.
     */
    fun sample(headingDeg: Double, rssiDb: Double) {
        if (phase != Phase.RUNNING) return
        val prev = lastHeading
        if (prev != null) {
            progressDeg += Geo.angularDistance(headingDeg, prev)
        }
        lastHeading = headingDeg
        val bin = ((headingDeg / 360.0 * BIN_COUNT).toInt()).mod(BIN_COUNT)
        bins[bin] += rssiDb
        binHits[bin]++
        if (coverageDeg() >= MIN_COVERAGE_DEG) finish()
    }

    /** Завершить вручную; возвращает результат или null (мало данных). */
    fun finish(): Result? {
        val cov = coverageDeg()
        val filled = binHits.count { it > 0 }
        if (filled < 4) {
            phase = Phase.IDLE
            return null
        }
        // Среднее по непустым бинам
        val means = DoubleArray(BIN_COUNT)
        for (i in 0 until BIN_COUNT) means[i] = if (binHits[i] > 0) bins[i] / binHits[i] else Double.NaN
        // Круговой пик: максимум среди непустых
        var peak = -1; var peakVal = Double.NEGATIVE_INFINITY
        for (i in 0 until BIN_COUNT) {
            if (!binHits[i].isNaNGuard()) continue
            if (means[i] > peakVal) { peakVal = means[i]; peak = i }
        }
        if (peak < 0) { phase = Phase.IDLE; return null }
        // Соседи ±2 бина (±30°)
        var nSum = 0.0; var nCnt = 0
        for (d in -4..4) {
            if (d == 0) continue
            val i = (peak + d).mod(BIN_COUNT)
            if (binHits[i] > 0) { nSum += means[i]; nCnt++ }
        }
        val neighborMean = if (nCnt > 0) nSum / nCnt else peakVal - 6.0
        val confidence = ((peakVal - neighborMean) / 8.0).coerceIn(0.0, 1.0)
        val bearing = (peak + 0.5) * 360.0 / BIN_COUNT
        result = Result(bearing, confidence, binHits.sum(), cov)
        phase = Phase.DONE
        return result
    }

    fun coverageDeg(): Double = binHits.count { it > 0 } * 360.0 / BIN_COUNT

    private fun Int.isNaNGuard(): Boolean = this > 0

    companion object {
        private const val BIN_COUNT = 24 // 15° на бин
        private const val MIN_COVERAGE_DEG = 300.0
    }
}