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

    /** Сглаженный темп вращения, °/с (0 — стоит/нет данных). Для подсказок UI. */
    var rotationRateDegPerSec: Double = 0.0
        private set

    /** Момента последнего заметного движения (мс) — для подсказки «замерь». */
    private var lastMoveMs: Long = 0L

    /** Стоит ли пользователь сейчас (heading стабилен и движения не было). */
    val isStanding: Boolean
        get() = System.currentTimeMillis() - lastMoveMs >= STAND_DWELL_MS

    /**
     * Подсказка темпа для UI: «крутитесь медленно», «ЗАМИРИТЕ — копим уровень», …
     * Опирается на сглаженный темп вращения и признак стоянки.
     */
    fun paceHint(): String = when {
        rotationRateDegPerSec <= 0.0 -> "ждём первый замер…"
        isStanding -> "ЗАМИРАЙТЕ — копим уровень в этом секторе"
        rotationRateDegPerSec > FAST_RATE_DPS ->
            "СЛИШКОМ БЫСТРО (${rotationRateDegPerSec.toInt()}°/с) — тормозите, уровни не успевают"
        rotationRateDegPerSec > STAND_RATE_DPS ->
            "Крутитесь (~${rotationRateDegPerSec.toInt()}°/с) — медленно, ~15°/с"
        else -> "Хорошо — держите темп и замирайте в секторе"
    }

    /**
     * Целевой азимут «стоп-и-смотри» протокола: центр ближайшего НЕзаполненного
     * бина. Стрелка компаса ведёт пользователя на этот угол — он поворачивается
     * вместе с телефоном/пеленгатором и замирает, пока бин не накопит пакеты.
     * null — вне RUNNING (все бины заполнены или скан не запущен).
     */
    val nextBinBearingDeg: Double?
        get() {
            if (phase != Phase.RUNNING) return null
            for (k in 0 until BIN_COUNT) {
                val i = (firstEmptyBin() + k).mod(BIN_COUNT)
                if (binHits[i] == 0) return (i + 0.5) * 360.0 / BIN_COUNT
            }
            return null
        }

    /** Индекс ближайшего пустого бина от текущего курса (стрелка-указатель). */
    private fun firstEmptyBin(): Int {
        val h = lastHeading ?: return 0
        val cur = ((h / 360.0 * BIN_COUNT).toInt()).mod(BIN_COUNT)
        return cur
    }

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
        rotationRateDegPerSec = 0.0
        lastMoveMs = System.currentTimeMillis()
    }

    fun cancel() {
        phase = Phase.IDLE
        result = null
    }

    /**
     * Добавить замер. headingDeg — истинный азимут телефона (компас),
     * rssiDb — сырой rx_rssi пакета.
     */
    fun sample(headingDeg: Double, rssiDb: Double, dtSec: Double = 0.0) {
        if (phase != Phase.RUNNING) return
        val prev = lastHeading
        if (prev != null) {
            val d = Geo.angularDistance(headingDeg, prev)
            progressDeg += d
            // Темп вращения, °/с — для подсказки «крутите медленнее».
            // dtSec == 0 (тесты/старый вызов) — темп не обновляем.
            if (dtSec > 0.0) {
                val inst = d / dtSec
                //EMA сглаживание: одиночный рывок компаса не должен дёргать подсказку
                rotationRateDegPerSec =
                    if (rotationRateDegPerSec == 0.0) inst
                    else rotationRateDegPerSec + 0.5 * (inst - rotationRateDegPerSec)
                // Момент последнего движения — для подсказки «замерь».
                if (inst > STAND_RATE_DPS) lastMoveMs = System.currentTimeMillis()
            }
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

        /* Диагностика: сколько сэмплов уже в «не сброшенном» секторе и сколько
           всего принято. Если samples растёт, а filledBins — 0, значит
           flushStand() никогда не вызывался (heading скачет внутри 7.5°)
           или финиш не наступает по другой причине. */
        lastSamples = totalSamples
        lastFilledBins = filledBins()
        lastPending = standCount

        if (filledBins() >= MIN_FILLED_BINS) finish()
    }

    // ── Счётчики диагностики (adb logcat -s NavigatorEngine) ────────────────

    /** Всего принято сэмплов в этом скане. */
    var lastSamples: Int = 0
        private set

    /** Заполненных бинов на момент последнего замера. */
    var lastFilledBins: Int = 0
        private set

    /** сэмплов в текущем (ещё не сброшенном в бин) секторе. */
    var lastPending: Int = 0
        private set

    /** Завершить вручную; возвращает результат или null (мало данных).
     *
     *  autoFinish=true (путь из [sample]): при полном покрытии режим
     *  автоматически отключается (DONE) — пользователь ничего не нажимает.
     *  autoFinish=false (кнопка «стоп»): покрытых бинов может не хватать —
     *  считаем результат по тому, что успели накопить (нужен ≥1 бин).
     */
    fun finish(autoFinish: Boolean = true): Result? {
        flushStand()
        val filled = filledBins()
        val minBins = if (autoFinish) MIN_FILLED_BINS else 1
        if (filled < minBins) {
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
        result = Result(bearing % 360.0, confidence, totalSamples, coverageDeg(), useMinimum)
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

        /**
         * Темп вращения, выше которого пользователь «крутится слишком быстро»
         * (°/с): пакеты идут раз в ~12 с, бин не успевает накопить уровни.
         */
        const val FAST_RATE_DPS = 40.0

        /**
         * Темп вращения, выше которого это ещё не «стоянка» (°/с). Ниже —
         * считаем, что пользователь замер в секторе и копим уровни.
         */
        const val STAND_RATE_DPS = 15.0

        /**
         * Сколько мс без заметного движения считать пользователя «замершим»
         * (подсказка «ЗАМИРАЙТЕ — копим уровень»).corresponds к ~2 пакетам.
         */
        const val STAND_DWELL_MS = 20_000L
    }
}