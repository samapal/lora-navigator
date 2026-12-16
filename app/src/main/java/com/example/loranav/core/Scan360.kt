package com.example.loranav.core

/**
 * Пеленг «телом-экраном» (360°): пользователь прижимает пеленгатор к груди
 * и поворачивается; тело гасит сигнал со спины на 8–15 дБ, компас даёт азимут.
 *
 * Протокол «стоп-и-смотри» (главная физическая поправка: RSSI приходит только
 * с пакетом, а авто-пинг — раз в 12 с, поэтому крутиться «за 20–30 секунд»
 * физически невозможно — бины остаются пустыми):
 *  - пользователь поворачивается по секторам и ЗАМИРАЕТ;
 *  - пока heading стабилен [STAND_STILL_DEG], все приходящие RSSI усредняются
 *    в текущий сектор (усреднение снижает σ и добавляет сэмплы в бин);
 *  - покрытие считается по непустым бинам, finish при [MIN_FILLED_BINS] бинах;
 *  - пик ищется по максимуму средних; дополнительно проверяется минимум (+180°):
 *    при «body fade» минимум часто резче пика.
 *
 * Чистая математика — тестируется без Android.
 */
class Scan360 {

    enum class Phase { IDLE, RUNNING, DONE }

    data class Result(
        val bearingDeg: Double,
        /** 0..1: насколько пик выражен относительно соседних секторов. */
        val confidence: Double,
        val samples: Int,
        val coverageDeg: Double,
        /** true — выбран минимум (цель за спиной), азимут уже развёрнут на 180°. */
        val viaMinimum: Boolean = false,
    )

    var phase: Phase = Phase.IDLE
        private set

    /** Угол, пройденный при вращении (сумма модулей покрытых дуг), градусы. */
    var progressDeg: Double = 0.0
        private set

    var result: Result? = null
        private set

    private val bins = DoubleArray(BIN_COUNT)
    private val binHits = IntArray(BIN_COUNT)
    private var lastHeading: Double? = null
    private var totalSamples = 0

    /** Текущий «стояночный» сектор: heading усредняется в него, пока не сдвинулся. */
    private var standHeading: Double = Double.NaN
    private var standSum = 0.0
    private var standCount = 0

    fun start() {
        phase = Phase.RUNNING
        progressDeg = 0.0
        result = null
        bins.fill(0.0); binHits.fill(0)
        lastHeading = null
        totalSamples = 0
        standHeading = Double.NaN
        standSum = 0.0
        standCount = 0
    }

    fun cancel() {
        phase = Phase.IDLE
        result = null
    }

    /**
     * Добавить замер. headingDeg — истинный азимут телефона (компас),
     * rssiDb — сырой rx_rssi пакета.
     */
    fun sample(headingDeg: Double, rssiDb: Double) {
        if (phase != Phase.RUNNING) return
        val prev = lastHeading
        if (prev != null) {
            progressDeg += Geo.angularDistance(headingDeg, prev)
        }
        lastHeading = headingDeg
        totalSamples++

        // Стояночное усреднение: если не сдвинулись более чем на STAND_STILL_DEG,
        // копим сэмплы в один сектор — каждый пакет даёт вклад в его среднее.
        if (standHeading.isNaN() || Geo.angularDistance(headingDeg, standHeading) > STAND_STILL_DEG) {
            flushStand()
            standHeading = headingDeg
            standSum = 0.0
            standCount = 0
        }
        standSum += rssiDb
        standCount++

        if (filledBins() >= MIN_FILLED_BINS) finish()
    }

    /** Завершить вручную; возвращает результат или null (мало данных). */
    fun finish(): Result? {
        flushStand()
        val cov = coverageDeg()
        val filled = filledBins()
        if (filled < MIN_FILLED_BINS) {
            phase = Phase.IDLE
            return null
        }
        // Среднее по непустым бинам
        val means = DoubleArray(BIN_COUNT) { i ->
            if (binHits[i] > 0) bins[i] / binHits[i] else Double.NaN
        }
        // Круговые максимум и минимум среди непустых
        var peak = -1; var peakVal = Double.NEGATIVE_INFINITY
        var trough = -1; var troughVal = Double.POSITIVE_INFINITY
        for (i in 0 until BIN_COUNT) {
            if (binHits[i] == 0) continue
            if (means[i] > peakVal) { peakVal = means[i]; peak = i }
            if (means[i] < troughVal) { troughVal = means[i]; trough = i }
        }
        if (peak < 0) { phase = Phase.IDLE; return null }

        // Контраст пика к соседям ±2 бина (±30°)
        val peakContrast = peakVal - neighborMean(means, peak)
        // При «body fade» минимум (цель за спиной) часто резче пика —
        // используем минимум, если его провал заметно глубже контраста пика.
        val troughContrast = neighborMean(means, trough) - troughVal
        val useMinimum = trough >= 0 && troughContrast > peakContrast + MIN_TROUGH_MARGIN_DB

        val bearing = (if (useMinimum) (trough + 0.5 + 12.0) else (peak + 0.5)) * 360.0 / BIN_COUNT
        val contrast = if (useMinimum) troughContrast else peakContrast
        val confidence = (contrast / 8.0).coerceIn(0.0, 1.0)
        result = Result(bearing % 360.0, confidence, totalSamples, cov, useMinimum)
        phase = Phase.DONE
        return result
    }

    /** Покрытые бины, ° — доля непустых бинов от круга. */
    fun coverageDeg(): Double = filledBins() * 360.0 / BIN_COUNT

    /** Сколько бинов уже заполнено (из MIN_FILLED_BINS). */
    fun filledBins(): Int = binHits.count { it > 0 }

    /** Сколько сэмплов ещё не сброшено в бин (текущая стоянка). */
    fun pendingStandSamples(): Int = standCount

    private fun neighborMean(means: DoubleArray, i: Int): Double {
        var sum = 0.0; var cnt = 0
        for (d in -4..4) {
            if (d == 0) continue
            val j = (i + d).mod(BIN_COUNT)
            if (binHits[j] > 0) { sum += means[j]; cnt++ }
        }
        // Пустые соседи считаем на 6 дБ хуже — консервативная оценка контраста
        val missing = 8 - cnt
        if (missing > 0 && means[i].isFinite()) sum += missing * (means[i] - 6.0)
        return if (cnt > 0) sum / 8.0 else (if (means[i].isFinite()) means[i] - 6.0 else 0.0)
    }

    /** Сбросить стояночный сектор в бин. */
    private fun flushStand() {
        if (standHeading.isNaN() || standCount == 0) return
        val bin = ((standHeading / 360.0 * BIN_COUNT).toInt()).mod(BIN_COUNT)
        bins[bin] += standSum
        binHits[bin] += standCount
        standSum = 0.0
        standCount = 0
    }

    companion object {
        private const val BIN_COUNT = 24 // 15° на бин

        /** Замер считается «стояночным», пока heading не сдвинулся больше этого. */
        const val STAND_STILL_DEG = 7.5

        /** Порог finish: 18 бинов из 24 (270° покрытия). */
        const val MIN_FILLED_BINS = 18

        /** Насколько провал минимума должен превышать контраст пика, чтобы выбрать минимум. */
        private const val MIN_TROUGH_MARGIN_DB = 2.0
    }
}