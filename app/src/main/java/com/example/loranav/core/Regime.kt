package com.example.loranav.core

/**
 * v5: режимный слой поверх FSM [NavMode] — выбор ИСТОЧНИКА стрелки.
 *
 * Разделение ответственности жёсткое:
 *  - [NavMode] (COLD/GO_TO/GRADIENT/CLOSE/FOUND) — ЧТО МЫ ЗНАЕМ о цели;
 *  - [Regime] — КЕМ ведётся стрелка прямо сейчас (лучи / зона / HotCold / латч).
 *
 * Regime читает mode/fastS/счётчики FSM, но НЕ пишет их (инвариант §1: FSM
 * read-only). Все решения — чистые функции от [ArrowInputs] и явного nowMs:
 * ни Android API, ни System.currentTimeMillis() внутри (тестируемость +
 * детерминированный реплей).
 *
 * Порядок проверки в [RegimeArbiter.decideRegime]: PROXIMITY → NEAR → ZONE →
 * BOOTSTRAP. Ближняя зона проверяется первой намеренно: именно там стрелка
 * обязана быть непрерывной любой ценой (§3), и провал в BOOTSTRAP у цели —
 * главный полевой дефект, который этот слой лечит.
 */
enum class Regime {
    /** Координат цели нет: ведёт ручной скан → HotCold → градиент. */
    BOOTSTRAP,

    /** Зона известна (σ ≤ 300 м, dist ≥ 2σ): ведёт центр зоны. */
    ZONE_GUIDE,

    /** Ближняя зона: HotCold / пассив / ручной скан, стрелка не гаснет. */
    NEAR_ZONE,

    /** Цель в 5–15 м: латч-азимут, TTL 300 с, стрелка НИКОГДА не null. */
    PROXIMITY,
}

/**
 * v5: чем ведётся стрелка в текущем тике.
 *
 * [NONE] — стрелки нет (бейдж «НЕТ ПЕЛЕНГА»); остальные значения — удержание,
 * UI рисует стрелку янтарной/пунктирной с подписью возраста.
 */
enum class ArrowHold {
    /** Стрелка живая, не удержание. */
    NONE,

    /** Удержан последний валидный азимут (латч). */
    LAST,

    /** Указан курсом движения (APPROACH при speed > 0.5). */
    COURSE,

    /** Указан на пик сетки HotCold (bestCell). */
    PEAK,
}

/**
 * v5: входы чистых decider'ов — снимок состояния движка на момент nowMs.
 *
 * Собирается в [NavigatorEngine.debugSnapshot] (реплей) и в updateBlind (прод).
 * Поля со значением null означают «источник недоступен», а не «ошибка».
 */
data class ArrowInputs(
    val nowMs: Long,
    val mode: NavMode,
    /** Медиана последних 5 пакетов (быстрый уровень FSM), дБм. */
    val fastS: Double?,
    val smoothedS: Double?,
    val rawS: Double?,
    /** own-фикс свеж (≤ OWN_FIX_MAX_AGE_MS): без него ZONE_GUIDE недоступен. */
    val ownFresh: Boolean,
    val ownLat: Double?,
    val ownLon: Double?,
    val ownSpeedMps: Double?,
    val ownCourseDeg: Double?,
    val headingDeg: Double?,
    val compassUntrusted: Boolean,
    val headingSilent: Boolean,
    /** Оценка цели по журналу ходьбы (null — гейт не пройден). */
    val spatialFix: SpatialLocator.Fix?,
    val raySolution: RayFix.Solution?,
    val rayCount: Int,
    val scanResult: Scan360.Result?,
    val scanPhase: String,
    val gradient: GradientTracker.Gradient?,
    /** Пик сетки HotCold (null — сетка пуста). */
    val bestCell: HotColdTracker.Cell?,
    val hotColdState: HotColdTracker.State?,
    val hotColdDeltaDb: Double?,
    val linkWarn: Boolean,
    val linkLost: Boolean,
    /** Текущий опубликованный азимут (для отчёта/диагностики). */
    val bearing: Double?,
    val bearingSource: String?,
    /** Оценка дистанции по RSSI, м (null — насыщение приёмника). */
    val estM: Double?,
) {
    /** own-координаты парой или null. */
    val ownPair: Pair<Double, Double>?
        get() = if (ownLat != null && ownLon != null) ownLat to ownLon else null

    /** Скорость движения, м/с (0 — нет данных). */
    val speed: Double get() = ownSpeedMps ?: 0.0

    /** Дистанция own → центр зоны, м (null — own не свеж или зоны нет). */
    val zoneDistM: Double?
        get() {
            val f = spatialFix ?: return null
            val o = ownPair ?: return null
            return Geo.distance(o.first, o.second, f.lat, f.lon)
        }

    /** Дистанция own → bestCell, м (null — нет own или bestCell). */
    val bestCellDistM: Double?
        get() {
            val c = bestCell ?: return null
            val o = ownPair ?: return null
            return Geo.distance(o.first, o.second, c.latCenter, c.lonCenter)
        }

    /** Зона информативна и не зеркальна (гейт §4). */
    val zoneInformative: Boolean
        get() = spatialFix != null && spatialFix!!.informative && !spatialFix!!.bimodal
}

/**
 * v5: решение о стрелке на момент nowMs.
 *
 * @property bearing азимут для UI; null — стрелки нет.
 * @property hold чем удерживаем (NONE — живое значение).
 * @property badge текст бейджа для UI («НЕТ ПЕЛЕНГА» и т.п.); null — бейджа нет.
 */
data class ArrowDecision(
    val bearing: Double?,
    val source: String,
    val regime: Regime,
    val hold: ArrowHold = ArrowHold.NONE,
    val badge: String? = null,
    val advice: String? = null,
)

/**
 * v5: чистый выбор режима по входам [ArrowInputs].
 *
 * Порядок: PROXIMITY → NEAR → ZONE → BOOTSTRAP (§4). Гистерезис 1.5σ…2σ
 * держит текущий режим, чтобы шум own-фикса не дёргал источник стрелки.
 */
object RegimeArbiter {

    /**
     * Выбрать режим.
     *
     * @param inputs входы на момент nowMs.
     * @param nowMs явное время (тестируемость/реплей).
     * @param currentRegime режим ДО этого вызова — для гистерезиса.
     * @param proxEnterStreak прямых пакетов ≥ −45 подряд (счётчик слоя, не FSM).
     * @param proxExitStreak прямых пакетов < −60 подряд.
     * @param nearRssiStreak прямых пакетов ≥ −60 подряд.
     */
    fun decideRegime(
        inputs: ArrowInputs,
        nowMs: Long,
        currentRegime: Regime,
        proxEnterStreak: Int,
        proxExitStreak: Int,
        nearRssiStreak: Int,
    ): Regime {
        val fastS = inputs.fastS
        val zoneOk = inputs.zoneInformative &&
            (inputs.spatialFix?.sigmaM ?: Double.MAX_VALUE) <= NavigatorEngine.SPATIAL_REGION_SIGMA_M
        val dist = inputs.zoneDistM

        // ── PROXIMITY: цель в 5–15 м. Стрелка здесь не гаснет никогда. ──
        val proxEnter = inputs.mode == NavMode.FOUND ||
            (inputs.mode == NavMode.CLOSE &&
                fastS != null && fastS >= NavigatorEngine.PROXIMITY_CLOSE_DBM) ||
            proxEnterStreak >= NavigatorEngine.REGIME_PROX_ENTER_STREAK
        if (proxEnter) return Regime.PROXIMITY

        // Выход из PROXIMITY: FSM ушёл из CLOSE/FOUND И прямых пакетов < −60
        // набрано достаточно. Иначе держим PROXIMITY (латч живёт свой TTL).
        if (currentRegime == Regime.PROXIMITY) {
            val fsmAway = inputs.mode != NavMode.FOUND &&
                inputs.mode != NavMode.CLOSE
            if (fsmAway && proxExitStreak >= NavigatorEngine.REGIME_PROX_EXIT_STREAK) {
                // падаем в NEAR/ZONE/BOOT по обычным правилам ниже
            } else {
                return Regime.PROXIMITY
            }
        }

        // ── NEAR ──
        val nearByGeometry = zoneOk && dist != null &&
            dist <= maxOf(1.5 * (inputs.spatialFix?.sigmaM ?: 0.0), NavigatorEngine.REGIME_NEAR_ENTER_MIN_M)
        val nearByRssi = fastS != null && fastS >= NavigatorEngine.REGIME_NEAR_RSSI_ENTER &&
            nearRssiStreak >= 2 &&
            (zoneOk || inputs.bestCell != null) &&
            !(zoneOk && dist != null && dist > maxOf(3.0 * (inputs.spatialFix?.sigmaM ?: 0.0), 100.0))
        if (nearByGeometry || nearByRssi) return Regime.NEAR_ZONE

        // Гистерезис: в «серой» полосе 1.5σ…2σ держим текущий режим, если он
        // уже NEAR и RSSI не ушёл ниже exit-порога.
        if (currentRegime == Regime.NEAR_ZONE && zoneOk && dist != null) {
            val sigma = inputs.spatialFix?.sigmaM ?: 0.0
            val exitFar = dist > maxOf(2.0 * sigma, NavigatorEngine.REGIME_FAR_ENTER_MIN_M)
            val rssiWeak = fastS == null || fastS < NavigatorEngine.REGIME_NEAR_EXIT_DBM
            if (!(exitFar && rssiWeak)) return Regime.NEAR_ZONE
        }

        // ── ZONE_GUIDE: own свеж, зона информативна, dist ≥ 2σ ──
        if (!inputs.ownFresh) return Regime.BOOTSTRAP
        if (zoneOk && dist != null &&
            dist > maxOf(2.0 * (inputs.spatialFix?.sigmaM ?: 0.0), NavigatorEngine.REGIME_FAR_ENTER_MIN_M)
        ) {
            return Regime.ZONE_GUIDE
        }

        return Regime.BOOTSTRAP
    }
}

private fun maxOf(a: Double, b: Double): Double = if (a > b) a else b