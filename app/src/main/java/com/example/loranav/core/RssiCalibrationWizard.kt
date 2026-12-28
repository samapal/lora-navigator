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

    // ── T3.3: однотап-калибровка «Я в 10 м от маяка, лицом к нему» ──────────

    /**
     * Дистанция однотап-калибровки, м.
     *
     * РОВНО 10 м, а не «у маяка»: на 1 м S ≈ −30 дБм, SX1262 уже в зоне
     * насыщения (SATURATION_DBM = −40 дБм), и уровень, взятый там, не несёт
     * информации о мощности — калибровка была бы мусорной.
     * 10 м — максимальная дистанция, на которой пользователь уверен называет
     * расстояние «на глаз» (маяк видно, промеряется по шагам).
     */
    const val ONE_TAP_DIST_M = 10.0

    /**
     * Минимум пакетов для однотап-калибровки.
     * Пакет маяка приходит раз в ~12 с: 3 пакета ≈ 36 с ожидания, за которые
     * мультипат успевает размазаться.
     */
    const val ONE_TAP_MIN_PACKETS = 3

    /**
     * Отсев насыщенных замеров: S выше этого уровня означает нелинейность
     * приёмника (SX1262, ≈ −40 дБм), и такой замер в медиану нельзя.
     * Порог −45 дБм: 5 дБ запаса под пик мультипата относительно порога
     * насыщения.
     */
    const val ONE_TAP_SATURATION_DBM = -45.0

    /**
     * Накопитель однотап-калибровки (T3.3).
     *
     * Сценарий в поле: оператор встаёт в ~10 м от маяка, разворачивается
     * К НИМУ пеленгатором (хват единый — горизонтально, верхним торцом
     * вперёд, антенна вертикально)
     * и жмёт одну кнопку. Дальше приложение само молчит
     * [ONE_TAP_MIN_PACKETS] пакетов, берёт медиану сырого S (не среднее:
     * одиночный сплеск мультипата на 15 дБ сдвинул бы среднее, медиана — нет)
     * и пересчитывает `rssi1m = S_med + 10·n·log10(ONE_TAP_DIST_M)`.
     *
     * Наклон `n` НЕ измеряется — остаётся прежним (в поле его берёт
     * [RssiCalibrationWizard.fit], если пользователь готов пройти точки).
     * Поэтому источник калибровки — [RssiCalibration.Source.ONE_TAP],
     * и Δ-тест по такой модели GO_TO не блокирует.
     *
     * Чистая логика — тестируется без Android; накопление пакетов
     * вызывает движок из onSample.
     */
    class OneTap {
        /** Сырые S всех замеров (насыщенные остаются — видны в отчёте). */
        private val samples = mutableListOf<Double>()

        /** Сколько пакетов уже накоплено (для UI «2/3»). */
        val collected: Int get() = samples.size

        /** Замеры, прошедшие отсев насыщения. */
        fun usableSamples(): List<Double> = samples.filter { it <= ONE_TAP_SATURATION_DBM }

        /** Готовность: набрано ≥ [ONE_TAP_MIN_PACKETS] неприемлемых по насыщению замеров. */
        val ready: Boolean get() = usableSamples().size >= ONE_TAP_MIN_PACKETS

        /** Все накопленные сырые S — диагностика/тесты. */
        fun raw(): List<Double> = samples.toList()

        /**
         * Сырой S пакета. true — замер принят в накопитель; false — отсёян
         * как насыщение (в unusable-список не попадает, но и в медиану — нет).
         */
        fun offer(sDb: Double): Boolean {
            if (sDb > ONE_TAP_SATURATION_DBM) return false
            samples += sDb
            return true
        }

        /** Медиана принятых замеров; null — нет ни одного неприемлемого. */
        fun medianS(): Double? = usableSamples().sorted().let { s ->
            when {
                s.isEmpty() -> null
                s.size % 2 == 1 -> s[s.size / 2]
                else -> (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
            }
        }

        /**
         * Результат однотапа: `rssi1m = S_med + 10·n·log10(ONE_TAP_DIST_M)`.
         *
         * @param n текущий показатель затухания среды (лес/поле) — из
         *   калибровки или из оценки [SpatialLocator], если она уже есть.
         * @return [OneTapResult] либо null, если пакетов недобрано.
         */
        fun result(n: Double): OneTapResult? {
            if (!ready) return null
            val med = medianS() ?: return null
            val nn = n.coerceIn(1.0, 8.0)
            return OneTapResult(
                rssi1m = med + 10.0 * nn * log10(ONE_TAP_DIST_M),
                medianS = med,
                usedPackets = usableSamples().size,
                n = nn,
            )
        }

        fun reset() {
            samples.clear()
        }
    }

    /** Итог однотап-калибровки (T3.3). */
    data class OneTapResult(
        /** Восстановленный уровень на 1 м, дБм. */
        val rssi1m: Double,
        /** Медиана сырых S, дБм (для UI: «показала −62 дБм на 10 м»). */
        val medianS: Double,
        /** Сколько пакетов вошло в медиану. */
        val usedPackets: Int,
        /** Показатель затухания, на котором считался пересчёт (не измерен). */
        val n: Double,
    )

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