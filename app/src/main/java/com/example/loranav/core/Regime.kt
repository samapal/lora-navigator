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

    // ── v5 P1: производные кандидаты стрелки ────────────────────────────────
    //
    // Все поля ниже — уже ГОТОВЫЕ азимуты (или null «кандидата нет»). Чистый
    // [RegimeArbiter.decideArrow] только ВЫБИРАЕТ между ними по режиму и не
    // пересчитывает геометрию: иначе в decider'е пришлось бы дублировать
    // гейты движка (Δ-тест, staleness ручного скана, shadowSuspect) и две
    // реализации неизбежно разъехались бы.
    //
    // Азимут на GPS маяка, если фикс валиден (Δ-тест пройден, σ ≤ GO_TO_SIGMA_M).
    val beaconBearingDeg: Double? = null,

    /**
     * Азимут РУЧНОГО результата скана, если он свеж: gate ≥ MEDIUM,
     * coveredSectors ≥ 5, !manualResultStale и возраст ≤ MANUAL_OVERRIDE_TTL_MS.
     * Пассивный результат сюда НЕ попадает — у него свой гейт ([passiveBearingDeg]).
     */
    val manualScanBearingDeg: Double? = null,

    /**
     * Азимут ПАССИВНОЙ «живой модели круга», если она ведёт стрелку:
     * coveredSectors ≥ PASSIVE_MIN_BINS и gate ≥ MEDIUM (§5).
     */
    val passiveBearingDeg: Double? = null,

    /** Азимут на точку пересечения лучей RayFix (null — решения нет). */
    val rayBearingDeg: Double? = null,

    /** σ большой оси RayFix, м (null — решения нет). */
    val raySigmaM: Double? = null,

    /** σ зоны SpatialLocator, м (null — зоны нет). */
    val zoneSigmaM: Double? = null,

    /**
     * v5.3 §1: surplus — контраст bestCell над сглаженным уровнем текущего
     * замера (bestCell.medianSdb − smoothedS, дБ; null — smoothedS нет).
     * Используется ТОЛЬКО гейтом подтверждённого RECEDE-разворота в [hotCold].
     */
    val bestCellSurplusDb: Double? = null,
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
        /* v5.1: ЭЛАСТИЧНОЕ ВЕТТО геометрии NEAR. Геометрический вход
           (dist ≤ max(1.5σ, 30 м)) разрешён только когда уровень НЕ опровергает
           близость: fastS == null (нет данных — старое поведение) ИЛИ
           fastS ≥ REGIME_NEAR_RSSI_VETO_DBM (−75). Полевое лого
           session-20261228: «пустой центр» зоны при S ≈ −80…−90 дБм удерживал
           NEAR_ZONE на минуты — уровень слабее −75 дБм цели в 1.5σ быть не
           может, значит геометрия (устаревший spatialFix) врёт. */
        val nearGeometryRssiOk = fastS == null ||
            fastS >= NavigatorEngine.REGIME_NEAR_RSSI_VETO_DBM
        val nearByGeometry = zoneOk && dist != null && nearGeometryRssiOk &&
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
        // v5.5: симметричный гистерезис — на подходе 1.5σ…2σ не проваливаемся в
        // BOOTSTRAP (поле 30.12 20:06: зона есть, стрелку увёл градиент).
        if (currentRegime == Regime.ZONE_GUIDE && zoneOk && dist != null && dist >= 10.0) {
            return Regime.ZONE_GUIDE
        }
        if (zoneOk && dist != null &&
            dist > maxOf(2.0 * (inputs.spatialFix?.sigmaM ?: 0.0), NavigatorEngine.REGIME_FAR_ENTER_MIN_M)
        ) {
            return Regime.ZONE_GUIDE
        }

        return Regime.BOOTSTRAP
    }

    // ── v5 P1: выбор ИСТОЧНИКА стрелки внутри режима ─────────────────────────
    //
    // §4.2.decideArrow — чистая функция: ни Android API, ни System.currentTimeMillis,
    // ни обращения к движку. Все кандидаты приходят ГОТОВЫМИ азимутами в
    // [ArrowInputs] (гейты Δ-теста, staleness ручного скана, shadowSuspect уже
    // применены движком) — иначе здесь пришлось бы дублировать их и две реализации
    // неизбежно разъехались бы.
    //
    // Приоритеты режимов различаются принципиально:
    //  - ZONE_GUIDE: HotCold/градиент/пассив НЕ ведут (зона точнее уровня);
    //  - NEAR_ZONE: HotCold ведёт, градиент — нет (уровень локален, градиент шумит);
    //  - BOOTSTRAP: градиент ведёт, лучи/пассив — нет (нет базы для геометрии);
    //  - PROXIMITY: живой источник — только свежий ближний азимут (bestCell в
    //    коридоре 5…20 м либо свежий ручной скан); всё остальное — удержание.

    /**
     * Выбрать источник стрелки для режима [regime].
     *
     * @param inputs входы на момент [nowMs].
     * @param regime режим из [decideRegime].
     * @param nowMs явное время (тестируемость/реплей).
     * @return решение; [ArrowDecision.bearing] == null означает «стрелки нет» —
     *   удержание ([ArrowHold]) применяет движок, а не этот decider.
     */
    fun decideArrow(
        inputs: ArrowInputs,
        regime: Regime,
        nowMs: Long,
    ): ArrowDecision {
        // ownFresh == false → ZONE_GUIDE недоступен (§4): без своей позиции
        // направление на зону не имеет смысла, остаётся только удержание.
        if (!inputs.ownFresh && regime == Regime.ZONE_GUIDE) {
            return ArrowDecision(
                bearing = null,
                source = "none",
                regime = regime,
                badge = BADGE_NO_OWN,
            )
        }

        return when (regime) {
            Regime.PROXIMITY -> proximity(inputs)
            Regime.ZONE_GUIDE -> zoneGuide(inputs)
            Regime.NEAR_ZONE -> nearZone(inputs)
            Regime.BOOTSTRAP -> bootstrap(inputs)
        }
    }

    /**
     * PROXIMITY (§3): стрелка не гаснет никогда, но ЖИВЫМ источником здесь
     * считается только свежий ближний азимут:
     *  - bestCell в коридоре [NavigatorEngine.PROXIMITY_MIN_CELL_DIST_M,
     *    NavigatorEngine.FOUND_BEST_CELL_MAX_DIST_M] (5…20 м) — сценарий
     *    «шаг-и-сравнение» у цели;
     *  - свежий РУЧНОЙ скан (все гейты §4 уже применены движком).
     *
     * Всё остальное — [ArrowDecision.bearing] == null, и движок читает это как
     * «держи латч» с бюджетом [NavigatorEngine.PROXIMITY_LATCH_TTL_MS], а не
     * «гаси»: непрерывность стрелки обеспечивает удержание, а не decider.
     *
     * Почему нельзя отдавать [ArrowInputs.bearing] как живой источник. В
     * [NavigatorEngine.regimeArrow] это значение — азимут ТЕКУЩЕГО тика, и он
     * живёт в том числе на FSM-латче FOUND-цепочки (шаг (c), 60 с). Отдав его
     * сюда, удержание стало бы САМОДОСТАТОЧНЫМ: якорь lastValidArrowMs
     * двигался бы каждым тиком этим же латчем, возраст удержания никогда не
     * рос и бюджет не истекал бы никогда — прямое нарушение §3 («таймеры не
     * стекают»). Именно это ломало ContinuousArrowTest (holdAgeMs == 0 при
     * мёртвых источниках).
     */
    private fun proximity(inputs: ArrowInputs): ArrowDecision {
        val o = inputs.ownPair
        val c = inputs.bestCell
        val d = inputs.bestCellDistM
        if (o != null && c != null && d != null &&
            d >= NavigatorEngine.PROXIMITY_MIN_CELL_DIST_M &&
            d <= NavigatorEngine.FOUND_BEST_CELL_MAX_DIST_M
        ) {
            return ArrowDecision(
                bearing = Geo.bearing(o.first, o.second, c.latCenter, c.lonCenter),
                source = "prox-cell",
                regime = Regime.PROXIMITY,
                advice = ADVICE_PROXIMITY,
            )
        }
        inputs.manualScanBearingDeg?.let {
            return ArrowDecision(
                bearing = it,
                source = "scan-manual",
                regime = Regime.PROXIMITY,
                advice = ADVICE_PROXIMITY,
            )
        }
        return ArrowDecision(
            bearing = null,
            source = "latch",
            regime = Regime.PROXIMITY,
            advice = ADVICE_PROXIMITY,
        )
    }

    /**
     * ZONE_GUIDE (§4.2): валидный GPS маяка (Δ-тест пройден движком) → центр
     * зоны → лучи, но только если зона потеряла информативность либо
     * σ_зоны > 150 м при σ_лучей ≤ 80 м. HotCold/градиент/пассив не ведут.
     */
    private fun zoneGuide(inputs: ArrowInputs): ArrowDecision {
        inputs.beaconBearingDeg?.let {
            return ArrowDecision(bearing = it, source = "beacon-gps", regime = Regime.ZONE_GUIDE)
        }
        val zoneSigma = inputs.zoneSigmaM
        val raySigma = inputs.raySigmaM
        /* v5 P1 (§4.2): «лучи только если зона потеряла информативность ИЛИ
           (σ_зоны > 150 && σ_лучей ≤ 80)».

           Условие «зона потеряла информативность» читается как «информативной
           оценки нет» — то есть spatialFix == null ИЛИ informative == false
           ИЛИ bimodal. Раньше здесь стояло `!inputs.zoneInformative`, но
           [ArrowInputs.zoneInformative] требует `spatialFix != null`, поэтому
           при spatialFix == null (зона вообще не построена — самый частый
           случай в ZONE_GUIDE) лучи не вели стрелку НИКОГДА: ветка была
           мёртвой. Теперь «нет зоны» и «зона не информативна» — одно и то же. */
        val zoneLost = !inputs.zoneInformative
        val raysBetter = inputs.rayBearingDeg != null &&
            zoneSigma != null && zoneSigma > RAY_BEATS_ZONE_SIGMA_M &&
            raySigma != null && raySigma <= RAY_BEATS_ZONE_RAY_SIGMA_M
        if ((zoneLost || raysBetter) && inputs.rayBearingDeg != null) {
            return ArrowDecision(
                bearing = inputs.rayBearingDeg,
                source = "rays",
                regime = Regime.ZONE_GUIDE,
            )
        }
        val o = inputs.ownPair
        val f = inputs.spatialFix
        if (inputs.zoneInformative && o != null && f != null) {
            return ArrowDecision(
                bearing = Geo.bearing(o.first, o.second, f.lat, f.lon),
                source = "zone",
                regime = Regime.ZONE_GUIDE,
            )
        }
        // Зона есть, но информативность потеряна и лучей нет — стрелки нет.
        return ArrowDecision(bearing = null, source = "none", regime = Regime.ZONE_GUIDE)
    }

    /**
     * NEAR_ZONE (§4.2): [RUNNING как сейчас] → свежий ручной скан → HotCold →
     * пассив → [v5.2: гейтованный резерв zone-near] → hold. Градиент не
     * ведёт: в ближней зоне уровень локален и честнее, чем пространственный
     * наклон по короткой базе.
     */
    private fun nearZone(inputs: ArrowInputs): ArrowDecision {
        // RUNNING: стрелку ведёт computeBearing (целевой бин) — regime-слой
        // сюда не вмешивается (§1: RUNNING байт-в-байт).
        if (inputs.scanPhase == SCAN_PHASE_RUNNING) {
            return ArrowDecision(
                bearing = inputs.bearing,
                source = inputs.bearingSource ?: "scan-running",
                regime = Regime.NEAR_ZONE,
            )
        }
        inputs.manualScanBearingDeg?.let {
            return ArrowDecision(bearing = it, source = "scan-manual", regime = Regime.NEAR_ZONE)
        }
        /* v5.6 WP-2: NEAR-veto на курс против ТЕСНОЙ информативной зоны.
           Полевой кейс 30.12 20:07 (разнос 171°): внутри NEAR_ZONE при обходе
           тесной зелёной зоны кандидат hotcold-approach вёл стрелку по курсу
           оператора, даже когда курс уводил В СТОРОНУ от центра зоны.
           Если зона информативна и точна (σ ≤ 50 м), вектор own→центр не
           вырожден (dist ≥ 10 м), а курс расходится с направлением на зону
           более чем на 90° — APPROACH отклоняется (null), и управление
           переходит к резерву zone-near (или удержанию), а не к курсу. */
        val vetO = inputs.ownPair
        val vetF = inputs.spatialFix
        var nearCourseVetoed = false
        if (inputs.zoneInformative && vetO != null && vetF != null) {
            val vetSigma = inputs.zoneSigmaM
            val vetDist = inputs.zoneDistM
            val vetCourse = inputs.ownCourseDeg
            if (vetSigma != null && vetSigma <= NEAR_VETO_ZONE_SIGMA_M &&
                vetDist != null && vetDist >= ZONE_NEAR_MIN_DIST_M &&
                vetCourse != null
            ) {
                val vetZoneBrg = Geo.bearing(vetO.first, vetO.second, vetF.lat, vetF.lon)
                if (Geo.angularDistance(vetCourse, vetZoneBrg) > NEAR_VETO_COURSE_DIVERGENCE_DEG) {
                    val hc = hotCold(inputs)
                    if (hc != null && hc.source == "hotcold-approach") {
                        // Veto rejects the APPROACH candidate: control
                        // passes to the zone-near fallback below (or hold),
                        // not to the operator course.
                        nearCourseVetoed = true
                    }
                }
            }
        }
        if (!nearCourseVetoed) {
            hotCold(inputs)?.let { return it.copy(regime = Regime.NEAR_ZONE) }
        }
        inputs.passiveBearingDeg?.let {
            return ArrowDecision(bearing = it, source = "passive", regime = Regime.NEAR_ZONE)
        }
        /* v5.2 §2: ГЕЙТОВАННЫЙ резерв на центр зелёной области. Полевой лог
           28.12 (кейс 20:47): при мёртвых HotCold/скане в NEAR_ZONE фолбэк на
           spatialFix вёл стрелку на фантомный центр («σ = 15 м при дистанции
           180 м»). Разрешаем резерв ТОЛЬКО при одновременном выполнении 4
           условий:
           1. зона информативна и не зеркальна (zoneInformative);
           2. dist != null && dist ≥ 10 м (вектор own→центр не вырожден);
           3. σ ≤ max(20 м, 0.5·dist) — защита от фантомов;
           4. нет признаков «пустого центра»: fastS == null || fastS ≥ −72 дБм
              ИЛИ dist ≥ 35 м. */
        val znDist = inputs.zoneDistM
        val znSigma = inputs.zoneSigmaM
        val znFastS = inputs.fastS
        if (inputs.zoneInformative && znDist != null && znDist >= ZONE_NEAR_MIN_DIST_M &&
            znSigma != null && znSigma <= maxOf(ZONE_NEAR_SIGMA_FLOOR_M, ZONE_NEAR_SIGMA_RATIO * znDist) &&
            ((znFastS == null || znFastS >= ZONE_NEAR_EMPTY_CENTER_DBM) ||
                znDist >= ZONE_NEAR_EMPTY_CENTER_DIST_M)
        ) {
            val znO = inputs.ownPair
            val znF = inputs.spatialFix
            if (znO != null && znF != null) {
                return ArrowDecision(
                    bearing = Geo.bearing(znO.first, znO.second, znF.lat, znF.lon),
                    source = "zone-near",
                    regime = Regime.NEAR_ZONE,
                )
            }
        }
        // Условия не выполнены — штатный hold/null (безусловное удержание
        // spatialFix в NEAR_ZONE запрещено).
        return ArrowDecision(bearing = null, source = "none", regime = Regime.NEAR_ZONE)
    }

    /**
     * BOOTSTRAP (§4.2): свежий ручной скан → HotCold (APPROACH/RECEDE) →
     * градиент (reliable, база ≥ 25 м, estM ≤ 250 м) → hold. Лучи и пассив
     * не ведут: базы для геометрии ещё нет.
     */
    private fun bootstrap(inputs: ArrowInputs): ArrowDecision {
        inputs.manualScanBearingDeg?.let {
            return ArrowDecision(bearing = it, source = "scan-manual", regime = Regime.BOOTSTRAP)
        }
        hotCold(inputs)?.let { return it.copy(regime = Regime.BOOTSTRAP) }
        val g = inputs.gradient
        if (g != null && g.reliable &&
            g.baseM >= GRADIENT_MIN_BASE_M &&
            (inputs.estM ?: Double.MAX_VALUE) <= GRADIENT_MAX_EST_M
        ) {
            return ArrowDecision(bearing = g.bearingDeg, source = "gradient", regime = Regime.BOOTSTRAP)
        }
        return ArrowDecision(bearing = null, source = "none", regime = Regime.BOOTSTRAP)
    }

    /**
     * HotCold-кандидат (§4.2): RECEDE → на bestCell, но только при
     * dist ≥ [NavigatorEngine.PROXIMITY_MIN_CELL_DIST_M] (5 м) — ближе цель
     * «под ногами», вектор вырожден; APPROACH → по курсу при speed > 0.5 м/с
     * с достоверным компасом.
     *
     * 180° запрещён: при dist < 5 м возвращаем null (hold), а не перевёрнутый
     * азимут — «вернитесь 2–3 шага» это advice, а не стрелка.
     */
    private fun hotCold(inputs: ArrowInputs): ArrowDecision? {
        val state = inputs.hotColdState ?: return null
        val o = inputs.ownPair ?: return null
        when (state) {
            HotColdTracker.State.RECEDE -> {
                val c = inputs.bestCell ?: return null
                val d = inputs.bestCellDistM ?: return null
                if (d < NavigatorEngine.PROXIMITY_MIN_CELL_DIST_M) return null
                /* v5.3 §1: ПОДТВЕРЖДЁННЫЙ разворот вместо RECEDE-рулетки.
                   Раньше ветка вела стрелку на bestCell безусловно — шумовая
                   дельта разворачивала оператора на ~180°. Теперь стрелка на
                   bestCell только при ВСЕХ условиях разом; иначе bearing =
                   null — стрелка уходит в янтарное удержание (hold).
                   ДОП-1: hotCold() не вызывается в Regime.PROXIMITY (там
                   proximity() со своим коридором
                   PROXIMITY_MIN_CELL_DIST_M…FOUND_BEST_CELL_MAX_DIST_M),
                   поэтому гейт dist ≥ RECEDE_CONFIRM_MIN_DIST_M здесь не
                   конфликтует с PROXIMITY и держится безусловно. */
                // 1) клетка пика набрана (≥ RECEDE_CONFIRM_MIN_N замеров);
                if (c.n < RECEDE_CONFIRM_MIN_N) return null
                // 2) вне «под ногами»;
                if (d < RECEDE_CONFIRM_MIN_DIST_M) return null
                // 3) клетка не старше 5 мин;
                if (inputs.nowMs - c.lastUpdatedMs > RECEDE_CONFIRM_MAX_CELL_AGE_MS) return null
                // 4) контраст пика над текущим уровнем ≥ RECEDE_CONFIRM_SURPLUS_DB;
                val surplus = inputs.bestCellSurplusDb
                if (inputs.smoothedS == null || surplus == null ||
                    surplus < RECEDE_CONFIRM_SURPLUS_DB
                ) return null
                // 5) подтверждение ВТОРЫМ источником: азимут на bestCell
                //    согласуется (разнос ≤ 60°) с зоной / лучами /
                //    градиентом (reliable) / пассивом (в входах уже гейтнут
                //    движком на coveredSectors ≥ 5), ЛИБО физика сетки:
                //    dist ≥ 30 м и surplus ≥ 10 дБ.
                val cellBrg = Geo.bearing(o.first, o.second, c.latCenter, c.lonCenter)
                val corroborated = listOfNotNull(
                    inputs.spatialFix?.let { f -> Geo.bearing(o.first, o.second, f.lat, f.lon) },
                    inputs.rayBearingDeg,
                    inputs.gradient?.takeIf { it.reliable }?.bearingDeg,
                    inputs.passiveBearingDeg,
                ).any { Geo.angularDistance(cellBrg, it) <= RECEDE_CONFIRM_AGREE_DEG }
                val gridConfident = d >= RECEDE_CONFIRM_GRID_DIST_M &&
                    surplus >= RECEDE_CONFIRM_GRID_SURPLUS_DB
                if (!corroborated && !gridConfident) return null
                return ArrowDecision(
                    bearing = cellBrg,
                    source = "hotcold-recede",
                    regime = Regime.BOOTSTRAP,
                )
            }
            HotColdTracker.State.APPROACH -> {
                if (inputs.speed <= APPROACH_MIN_SPEED_MPS) return null
                if (inputs.compassUntrusted || inputs.headingSilent) return null
                val course = inputs.ownCourseDeg ?: return null
                return ArrowDecision(
                    bearing = course,
                    source = "hotcold-approach",
                    regime = Regime.BOOTSTRAP,
                )
            }
            HotColdTracker.State.FLAT -> return null
        }
    }

    /** Бейдж «НЕТ СВОЕЙ ПОЗИЦИИ» (§4: ownFresh == false). */
    const val BADGE_NO_OWN = "НЕТ СВОЕЙ ПОЗИЦИИ"

    /** Advice PROXIMITY (§3, дословно). */
    const val ADVICE_PROXIMITY = "МАЯК В 5–15 М — ПОВОРАЧИВАЙТЕСЬ, ИЩИТЕ МАКСИМУМ дБм"

    /** Фаза скана RUNNING — строкой, чтобы decider не зависел от Scan360.Phase. */
    const val SCAN_PHASE_RUNNING = "RUNNING"

    /** σ_зоны, выше которой лучи (при σ_лучей ≤ порога) обгоняют зону, м. */
    const val RAY_BEATS_ZONE_SIGMA_M = 150.0

    /** σ_лучей, при которой они обгоняют расплывшуюся зону, м. */
    const val RAY_BEATS_ZONE_RAY_SIGMA_M = 80.0

    /** Минимальная база градиента, чтобы вести стрелку в BOOTSTRAP, м. */
    const val GRADIENT_MIN_BASE_M = 25.0

    /** Максимальная оценка дистанции для градиента в BOOTSTRAP, м. */
    const val GRADIENT_MAX_EST_M = 250.0

    /** Минимальная скорость, при которой APPROACH ведёт стрелку по курсу, м/с. */
    const val APPROACH_MIN_SPEED_MPS = 0.5

    /** v5.2 §2: минимальная own→центр дистанция для резерва zone-near, м. */
    const val ZONE_NEAR_MIN_DIST_M = 10.0

    /** v5.2 §2: нижняя планка σ для гейта фантомов zone-near, м. */
    const val ZONE_NEAR_SIGMA_FLOOR_M = 20.0

    /** v5.2 §2: доля дистанции в σ-гейте фантомов zone-near (0.5·dist). */
    const val ZONE_NEAR_SIGMA_RATIO = 0.5

    /** v5.2 §2: уровень «пустого центра» zone-near, дБм. */
    const val ZONE_NEAR_EMPTY_CENTER_DBM = -72.0

    /** v5.2 §2: дистанция, при которой «пустой центр» уже неvet-ится, м. */
    const val ZONE_NEAR_EMPTY_CENTER_DIST_M = 35.0

    /** v5.6 WP-2: σ тесной зелёной зоны для NEAR-veto на курс, м. */
    const val NEAR_VETO_ZONE_SIGMA_M = 50.0

    /** v5.6 WP-2: угловой порог расхождения курса с направлением на зону, °. */
    const val NEAR_VETO_COURSE_DIVERGENCE_DEG = 90.0

    // ── v5.3 §1: гейты ПОДТВЕРЖДЁННОГО RECEDE-разворота ──────────────────────
    //
    // Все семь — параметры гейта в ветке RECEDE [hotCold]. Шумовая дельта
    // больше не разворачивает стрелку на ~180° без подтверждения.

    /** v5.3 §1: минимальное число замеров в клетке пика. */
    const val RECEDE_CONFIRM_MIN_N = 3

    /** v5.3 §1: минимальная own→bestCell дистанция (вне PROXIMITY-вырождения), м. */
    const val RECEDE_CONFIRM_MIN_DIST_M = 8.0

    /** v5.3 §1: максимальный возраст клетки пика, мс (5 мин). */
    const val RECEDE_CONFIRM_MAX_CELL_AGE_MS = 300_000L

    /** v5.3 §1: минимальный контраст bestCell над smoothedS, дБ. */
    const val RECEDE_CONFIRM_SURPLUS_DB = 6.0

    /** v5.3 §1: допуск согласования азимута со вторым источником, °. */
    const val RECEDE_CONFIRM_AGREE_DEG = 60.0

    /** v5.3 §1: «физика сетки» — дистанция без второго источника, м. */
    const val RECEDE_CONFIRM_GRID_DIST_M = 30.0

    /** v5.3 §1: «физика сетки» — surplus без второго источника, дБ. */
    const val RECEDE_CONFIRM_GRID_SURPLUS_DB = 10.0
}

private fun maxOf(a: Double, b: Double): Double = if (a > b) a else b