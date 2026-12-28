package com.example.loranav.core

/**
 * Слепой поиск маяка ПО УРОВНЮ СИГНАЛА — когда координат маяка (его GPS) нет.
 *
 * Даёт рекомендованный азимут стрелки компаса без единой координаты цели,
 * опираясь только на измеренный RSSI и азимут компаса:
 *
 *  1. **Скан 360°** дал пик (или минимум) — идём в сторону этого азимута.
 *     Это самый достоверный источник направления.
 *  2. **Два и более скана с разных точек** — [RayFix] находит точку пересечения
 *     лучей; идём к ней (оценка координат «из ничего»).
 *  3. **Сканов ещё нет** — ведём стрелку по росту сигнала при движении
 *     (градиент по пройденному пути); без движения азимута нет.
 *
 * Класс не знает ни о протоколе, ни об Android — вся математика тестируется.
 */
class BlindLocator {

    /** Фаза слепого поиска — для UI и подсказок. */
    enum class Phase {
        /** Нет ни скана, ни движения — нужно повернуться/пойти. */
        NEEDS_SCAN,

        /** Есть направление (пик скана или градиент) — идём змейкой по стрелке. */
        FOLLOW_BEARING,

        /** Есть оценка координат по пересечению лучей — идём к точке. */
        GO_TO_FIX,

        /** Цель рядом (сигнал насыщает приёмник) — осматривайтесь визуально. */
        CLOSE,
    }

    /** Результат расчёта Recommendations: azimut + фаза + пояснение. */
    data class Recommendation(
        /** Рекомендованный азимут стрелки, градусы (0 = север); null — идти некуда. */
        val bearingDeg: Double?,
        val phase: Phase,
        /** Оценка дистанции до цели, м (null — не оценивается). */
        val estDistanceM: Double?,
        /** Человекочитаемое состояние для UI/журнала. */
        val note: String,
    )

    /**
     * Рассчитать рекомендацию.
     *
     * @param scanBearing азимут пика последнего завершённого скана 360° (null — нет).
     * @param scanConfidence уверенность пика 0..1 (низкая — пик шумный).
     * @param gradientBearing азимут роста сигнала по пройденному пути (null — нет/недостоверен).
     * @param gradientReliable достоверен ли градиент (база пути ≥ minBaseM).
     * @param smoothedRssi сглаженный уровень, дБм (null — пакетов ещё нет).
     * @param rssiEstM оценка дистанции по RSSI (null — насыщение или нет данных).
     * @param headingDeg текущий азимут пользователя (для «змейки»/нот).
     * @param scanShadowSuspect Commit 2: признак «ось тела» из
     *   [Scan360.Result.shadowSuspect] — явное третье условие отсечения
     *   скана. По существу дубль (shadow уже даёт confidence = 0.25 <
     *   [SCAN_MIN_CONFIDENCE]), но дубль делает отсечение ЯВНЫМ: сейчас оно
     *   держится только на согласовании двух чисел в разных файлах, и любое
     *   снижение [SCAN_MIN_CONFIDENCE] убрало бы его незамеченным.
     *   Default false — существующие вызовы/тесты не меняются.
     */
    fun recommend(
        scanBearing: Double?,
        scanConfidence: Double,
        gradientBearing: Double?,
        gradientReliable: Boolean,
        smoothedRssi: Double?,
        rssiEstM: Double?,
        headingDeg: Double?,
        scanShadowSuspect: Boolean = false,
    ): Recommendation {
        // Насыщение приёмника (цель в tens of meters) —视觉осмотр.
        if (smoothedRssi != null && smoothedRssi >= RssiCalibration.SATURATION_DBM - 5.0) {
            return Recommendation(null, Phase.CLOSE, rssiEstM, "Цель рядом — осматривайтесь визуально")
        }
        // Нет вообще никакого сигнала.
        if (smoothedRssi == null) {
            return Recommendation(null, Phase.NEEDS_SCAN, null, "Ожидание пакетов от маяка…")
        }

        // 1) Пик скана 360° — самый достоверный направление-источник.
        //    Низкая уверенность (<0.3) — пик шумный, не ведём по нему стрелку.
        //    Commit 2: ось тела (shadowSuspect) — отдельное вето: confidence
        //    там уже 0.25, но вето не должно зависеть от значения порога.
        if (scanBearing != null && !scanShadowSuspect &&
            scanConfidence > SCAN_MIN_CONFIDENCE
        ) {
            val via = if (scanConfidence > 0.7) "уверенный пик скана" else "пик скана (низкая уверенность)"
            return Recommendation(
                scanBearing, Phase.FOLLOW_BEARING, rssiEstM,
                "Идите по стрелке ($via). Змейка ±2 м, следите за ростом сигнала.",
            )
        }

        // 2) Градиент по пути — растёт сигнал при движении.
        if (gradientBearing != null && gradientReliable) {
            return Recommendation(
                gradientBearing, Phase.FOLLOW_BEARING, rssiEstM,
                "Сигнал растёт в этом направлении — идите змейкой по стрелке.",
            )
        }

        // 3) Ничего направленного нет: нужен скан или движение.
        val hint = if (headingDeg == null) {
            "Сделайте СКАН 360°: держите пеленгатор ГОРИЗОНТАЛЬНО, верхним торцом вперёд, " +
                "и по секторам ЗАМИРАЙТЕ."
        } else {
            "Направлений нет — идите вперёд змейкой или сделайте СКАН 360° на месте."
        }
        return Recommendation(null, Phase.NEEDS_SCAN, rssiEstM, hint)
    }

    /**
     * Слепой азимут «к точке» по оценке пересечения лучей [RayFix.Solution].
     * Выше приоритета, чем пик скана: это уже координатная оценка цели.
     *
     * @return азимут градусы (0 = север) или null, если оценка вырождена.
     */
    fun bearingToFix(
        ownLat: Double,
        ownLon: Double,
        sol: RayFix.Solution?,
        evaluate: Boolean = true,
    ): Double? {
        if (sol == null || !evaluate) return null
        return Geo.bearing(ownLat, ownLon, sol.lat, sol.lon)
    }

    /**
     * Насколько сильно стоит доверять направлению из двух источников и выбрать
     * одно. Скан-пик важнее градиента, если он достоверен.
     */
    fun preferScanOverGradient(scanBearing: Double?, scanConfidence: Double): Boolean =
        scanBearing != null && scanConfidence > SCAN_MIN_CONFIDENCE

    companion object {
        /** Минимальная уверенность пика скана, чтобы вести по нему стрелку. */
        const val SCAN_MIN_CONFIDENCE = 0.3
    }
}