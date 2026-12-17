package com.example.loranav.core

import kotlin.math.abs
import kotlin.math.max

/**
 * Машина состояний пеленга: COLD → GO_TO → GRADIENT → CLOSE → FOUND.
 *
 * Ключевые правила (из разбора Qwen/Gemini):
 *  - GPS и RSSI НЕ усредняются, а проверяются на непротиворечивость (Δ-тест);
 *  - градиент строится по метрам пройденного пути (одометрия), не по времени;
 *  - «теневой клин» от неудачного шага — бесплатная направтивная информация;
 *  - пеленг по градиенту показывается только внутри «конуса» GRADIENT_CONE_M;
 *  - при RSSI > SATURATION_dbm дистанция по сигналу не считается (насыщение SX1262).
 */
class NavigatorEngine {

    var calibration = RssiCalibration()

    val odometer = Odometer()
    val scan = Scan360()
    private val beacon = BeaconTracker()

    /** Выбранный узел-маяк (node num); остальные пакеты игнорируются. */
    var selectedNode: Long? = null

    var own: OwnFix? = null
        private set

    /**
     * Грубый фикс (cell/Wi-Fi без GNSS-фиксации, точность > MAX_OWN_ACCURACY_M):
     * в помещении телефон рисует «какие-то координаты» и прыгает на сотни метров.
     * Такой фикс показывается на карте, но НЕ идёт в одометрию, origin и градиент.
     */
    var ownCoarse: OwnFix? = null
        private set

    /** Позиция для UI: хороший фикс либо, если его нет, грубый (с пометкой в advice). */
    val ownDisplay: OwnFix? get() = own ?: ownCoarse

    var headingDeg: Double? = null
        private set

    /**
     * true — азимут с GAME_ROTATION_VECTOR (нет магнитометра, не привязан к северу):
     * пеленг по такому компасу помечаем как недостоверный.
     */
    var headingFusionUnreliable: Boolean = false
        private set

    /** Трекер лучей сканов: оценка координат пересечением (RayFix). */
    val rayFix = RayFix.Tracker()

    private val smoother = RssiSmoother()
    private val gradient = GradientTracker()

    /** Окно медианы перед EMA: одиночные всплески RSSI (насыщение, multipath) режутся. */
    private val rawWindow = ArrayDeque<Double>()

    private var smoothedRssi: Double? = null
    private var lastSnr: Double? = null
    private var lastHopCount = 0

    private var mode = NavMode.COLD
    private var bearing: Double? = null
    private var adviceText = ""
    private var deltaDb: Double? = null
    private var deltaFailStreak = 0
    private var wedgeBearing: Double? = null

    // Локальная система координат градиента (ENU от первого фикса)
    private var originLat: Double? = null
    private var originLon: Double? = null
    private var lastSamplePathM = Double.NaN

    fun setHeading(deg: Double, fusionIsGame: Boolean = false) {
        headingDeg = deg
        headingFusionUnreliable = fusionIsGame
    }

    fun onOwnFix(f: OwnFix) {
        // Фикс без GNSS-фиксации (точность > 150 м — cell/Wi-Fi в помещении):
        // координаты «плывут» на сотни метров, в навигацию не берём — только на карту.
        if (f.accuracyM > MAX_OWN_ACCURACY_M) {
            ownCoarse = f
            return
        }
        ownCoarse = null
        own = f
        if (originLat == null) {
            originLat = f.lat
            originLon = f.lon
        }
        odometer.add(f.lat, f.lon, f.tsMs)
    }

    /** Сброс при смене выбранного узла. */
    fun resetForNode() {
        smoother.reset()
        gradient.reset()
        beacon.reset()
        scan.cancel()
        rayFix.clear()
        raySolution = null
        smoothedRssi = null
        rawWindow.clear()
        lastSnr = null
        mode = NavMode.COLD
        bearing = null
        deltaDb = null
        deltaFailStreak = 0
        wedgeBearing = null
        lastSamplePathM = Double.NaN
        rssiHistory.clear()
    }

    /** Последний завершённый скан добавлен в трекер лучей; пересчитываем оценку. */
    private fun onScanFinished() {
        val r = scan.result ?: return
        val o = own ?: return
        rayFix.add(
            RayFix.Ray(
                lat = o.lat,
                lon = o.lon,
                bearingDeg = r.bearingDeg,
                confidence = r.confidence,
                timeSec = System.currentTimeMillis() / 1000L,
            ),
        )
        originLat?.let { oLat -> originLon?.let { oLon -> raySolution = rayFix.estimate(oLat, oLon) } }
    }

    /** Оценка координат цели по пересечению лучей (null — вырожденные лучи). */
    private var raySolution: RayFix.Solution? = null

    fun onSample(s: MeshSample, nowMs: Long = System.currentTimeMillis()) {
        if (s.nodeNum.toLong() != selectedNode) return
        // Не наш канал геометрии и не прямые замеры — в фильтр не берём
        if (s.viaMqtt) return
        if (s.hops > 0) {
            lastHopCount++
            return
        }
        val rssi = s.rssiDb ?: return
        // Медиана-3 перед EMA: уровень около насыщения (устройства рядом) шумит
        // на ±10–15 дБ, одиночный всплеск не должен дёргать шкалу и режимы.
        rawWindow.addLast(rssi.toDouble())
        while (rawWindow.size > RAW_WINDOW) rawWindow.removeFirst()
        val median = rawWindow.sorted().let { it[it.size / 2] }
        smoothedRssi = smoother.step(median)
        s.snr?.let { lastSnr = it }

        // Пеленг телом-экраном: косим каждый замер; завершённый скан становится лучом
        headingDeg?.let { h ->
            val wasDone = scan.phase == Scan360.Phase.DONE
            scan.sample(h, rssi.toDouble())
            if (!wasDone && scan.phase == Scan360.Phase.DONE) onScanFinished()
        }

        // Координаты маяка (если пришли и валидны) + кросс-валидация с сигналом.
        // Узел БЕЗ GNSS-лока («no sats, no gps lock») часто ретранслирует
        // stale/manual координаты: RTC синхронизирован приложением → время
        // «свежее», sats_in_view может быть >0 (спутники видны, но нет lock).
        // Физика не дрейфует: мощный сигнал рядом не может соответствовать
        // фиксу в сотни километров — такой фикс отклоняем.
        s.position?.let { pos ->
            val fix = beacon.accept(pos, nowMs)
            val o2 = own
            val sm = smoothedRssi
            if (fix != null && o2 != null && sm != null) {
                val maxM = if (sm < RssiCalibration.SATURATION_DBM)
                    calibration.distanceFrom(sm) * 8.0 + 300.0
                else 100.0 // насыщение приёмника: цель в пределах десятков метров
                val d = Geo.distance(o2.lat, o2.lon, fix.lat, fix.lon)
                if (d > maxM) {
                    beacon.rejectCurrent(
                        "координаты маяка (%.0f км) не сходятся с сигналом (~%.0f м по RSSI) — " .format(d / 1000.0, maxM) +
                            "узел без GNSS-лока, координата stale/manual"
                    )
                }
            }
        }

        // Сэмпл градиента — по метрам пути, не по времени
        val o = own
        val oLat = originLat
        val oLon = originLon
        if (o != null && oLat != null && oLon != null) {
            val pathM = odometer.totalM
            if (lastSamplePathM.isNaN() || pathM - lastSamplePathM >= 5.0) {
                val (e, n) = Geo.toENU(oLat, oLon, o.lat, o.lon)
                gradient.add(GradientTracker.Sample(pathM, smoothedRssi!!, e, n))
                lastSamplePathM = pathM
                // Теневой клин: направление движения, после которого RSSI упал ≥3 дБ.
                // Запрещённая полуплоскость центрирована именно на этом направлении —
                // храним БЕЗ +180 (старый код хранил «на цель» и в computeBearing
                //否决ал градиент ровно тогда, когда тот согласовывался с клином).
                gradient.detectShadowDrop()?.let { dropBrg ->
                    wedgeBearing = dropBrg
                }
            }
        }
        recompute(nowMs)
    }

    /** Периодический пересчёт (старение фикса маяка и т.п.). */
    fun tick(nowMs: Long = System.currentTimeMillis()) = recompute(nowMs)

    /**
     * Тренд по последним сглаженным замерам, когда градиента ещё нет (цель рядом,
     * шагов не было): сравниваем текущий RSSI с тем, что было TRUST_WINDOW замеров назад.
     */
    private val rssiHistory = ArrayDeque<Double>()

    private fun rssiTrend(): String {
        rssiHistory.addLast(smoothedRssi ?: return "STEADY")
        while (rssiHistory.size > TREND_WINDOW) rssiHistory.removeFirst()
        if (rssiHistory.size < 3) return "STEADY"
        val delta = rssiHistory.last() - rssiHistory.first()
        return when {
            delta > 1.0 -> "APPROACH"
            delta < -1.0 -> "RECEDE"
            else -> "STEADY"
        }
    }

    private fun recompute(nowMs: Long) {
        val sm = smoothedRssi
        val o = own
        val fix = beacon.currentFix(nowMs)
        val dist = if (fix != null && o != null) Geo.distance(o.lat, o.lon, fix.lat, fix.lon) else null

        // Оценка дистанции по RSSI (с защитой от насыщения приёмника)
        val estM = sm?.let {
            if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it)
        }

        // Δ-тест непротиворечивости GPS ↔ RSSI (§3.1)
        deltaDb = if (dist != null && sm != null) sm - calibration.predict(dist) else null
        deltaDb?.let { d ->
            // Δ < −10 дБ при хорошем GNSS — между вами экран (холм/здание/лес);
            // Δ > +8 дБ — маяк ближе, чем рисует его GPS. Два отказа подряд —
            // координаты маяка перестают быть валидатором GO-TO.
            deltaFailStreak = if (d < -10.0 || d > 8.0) deltaFailStreak + 1 else 0
        }

        // Выбор режима. Приоритет: насыщение приёмника → FOUND, ближняя зона → CLOSE,
        // валидный GPS маяка → GO_TO (если RSSI ему не противоречит), иначе градиент/COLD.
        // Гистерезис на порогах CLOSE/FOUND: без него шумящий RSSI на столе
        // дёргает advice и режим туда-сюда каждые пару пакетов.
        val prevMode = mode
        val inCloseZone = prevMode == NavMode.CLOSE || prevMode == NavMode.FOUND
        val closeThreshold =
            if (inCloseZone) RssiCalibration.CLOSE_DBM + CLOSE_HYSTERESIS_DB
            else RssiCalibration.CLOSE_DBM
        mode = when {
            sm == null -> NavMode.COLD
            // SX1262 насыщается около -40 дБм: цель рядом, дистанция по сигналу meaningless
            dist != null && dist < 15.0 && sm >= RssiCalibration.SATURATION_DBM - 5.0 -> NavMode.FOUND
            sm >= closeThreshold -> NavMode.CLOSE
            fix != null && fix.sigmaM <= 100.0 && deltaFailStreak < 2 -> NavMode.GO_TO
            fix != null && fix.sigmaM <= 400.0 -> NavMode.GRADIENT
            else -> NavMode.COLD
        }

        // Пеленг
        val grad = gradient.estimate(calibration.sigmaR)
        bearing = computeBearing(mode, fix, dist, grad, estM)

        adviceText = buildAdvice(mode, prevMode, fix, dist, estM, sm, grad, deltaDb, deltaFailStreak)
    }

    private fun computeBearing(
        mode: NavMode,
        fix: BeaconTracker.BeaconFix?,
        dist: Double?,
        grad: GradientTracker.Gradient?,
        estM: Double?,
    ): Double? {
        val o = own ?: return null
        when {
            mode == NavMode.FOUND -> return null
            mode == NavMode.GO_TO && fix != null ->
                return Geo.bearing(o.lat, o.lon, fix.lat, fix.lon)
            // Скан 360° дал пик — верим ему в ближней зоне; с недостоверным
            // компасом (GAME_ROTATION_VECTOR) пеленг по скану запрещён
            scan.result != null && scan.result!!.confidence > 0.3 && !headingFusionUnreliable ->
                return scan.result!!.bearingDeg
            grad != null && grad.reliable -> {
                // Конус градиента на всенаправленных: ~250 м
                val range = estM ?: dist ?: Double.MAX_VALUE
                if (range <= GRADIENT_CONE_M) {
                    // Теневой клин: цель точно НЕ в полуплоскости направления
                    // движения (wedgeBearing). Если градиент смотрит туда — он
                    // противоречит теневому наблюдению: НЕ разворачиваем его,
                    // а否决аем (старый код разворачивал на 180°, получая пеленг
                    // на сам клин). Ложный градиент без клина оставляем.
                    val w = wedgeBearing
                    if (w != null && Geo.angularDistance(grad.bearingDeg, w) < 90.0) {
                        return null
                    }
                    return grad.bearingDeg
                }
            }
        }
        return null
    }

    private fun buildAdvice(
        mode: NavMode,
        prev: NavMode,
        fix: BeaconTracker.BeaconFix?,
        dist: Double?,
        estM: Double?,
        sm: Double?,
        grad: GradientTracker.Gradient?,
        delta: Double?,
        fails: Int,
    ): String {
        if (selectedNode == null) return "Выберите узел-маяк (панель 02)"
        if (sm == null) return "ОЖИДАНИЕ ПАКЕТОВ ОТ МАЯКА…"
        // Честный статус собственной позиции: в помещении телефон рисует
        // «какие-то координаты» по сотам — GNSS-фиксации не было
        val ownNote = when {
            ownCoarse != null && own == null ->
                " [СВОЯ ПОЗИЦИЯ ГРУБАЯ — нет GNSS-фиксации]"
            else -> ""
        }
        if (mode == NavMode.FOUND) return "ЦЕЛЬ ОБНАРУЖЕНА — осматривайтесь визуально$ownNote"
        if (mode == NavMode.CLOSE) {
            val sb = when (scan.phase) {
                // Честная инструкция «стоп-и-смотри»: RSSI идёт только с пакетом
                // (раз в 12 с), «360° за 20–30 с» физически невозможно.
                Scan360.Phase.RUNNING ->
                    " СКАН 360°: бины ${scan.filledBins()}/${Scan360.MIN_FILLED_BINS}. " +
                        "Поворачивайтесь по секторам и ЗАМИРАЙТЕ на 30–40 с в каждом — " +
                        "усредняем RSSI стоя. Телефон держите горизонтально в вытянутой руке."
                else -> ""
            }
            return "БЛИЖНЯЯ ЗОНА — змейка ±2 м, «шаг-и-сравнение».$sb$ownNote"
        }
        when (mode) {
            NavMode.GO_TO -> {
                if (fails >= 2) return "GPS маяка противоречит сигналу (Δ=" +
                    (delta?.let { "%.0f".format(it) } ?: "—") + " дБ) — перехожу на градиент"
                val sig = fix?.sigmaM?.let { " ±%.0f м".format(it) } ?: ""
                return "ИДИТЕ К ТОЧКЕ GPS маяка (сигма$sig). RSSI — валидатор."
            }
            NavMode.GRADIENT -> {
                // Физика: критерий |∇|·база ≥ 2σ требует пройти ≈ 0.92·d при σ=6 дБ
                val needM = (estM ?: dist)?.let { d -> "%.0f".format(0.92 * d) }
                val baseHint = needM?.let { " (нужно пройти ~$it м)" } ?: ""
                val g = if (grad?.reliable == true)
                    "градиент достоверен (Δ${"%.1f".format(grad.deltaDb)} дБ / ${grad.baseM.toInt()} м)"
                else "копите путь: нужно ≥25 м выборки для градиента$baseHint"
                return "ГРАДИЕНТ: $g. Двигайтесь по прямой 50–100 м, телефон горизонтально в вытянутой руке (хват не менять — поворот корпуса даёт ложные ±5–10 дБ)."
            }
            else -> {
                // RayFix: «приблизительные координаты по одному сигналу»
                rayFix.lastRejectReason?.let { return "COLD: скан $it" }
                beacon.lastRejectReason?.let { return "COLD: $it. Пеленг по градиенту — только внутри ~250 м." }
                return "COLD: координат маяка нет. Сделайте 2–3 скана 360° с разных точек (разнос ≥20° по азимуту) — оценка по пересечению лучей."
            }
        }
    }

    fun state(): NavState {
        val fix = beacon.currentFix()
        val o = own
        val sm = smoothedRssi
        val dist = if (fix != null && o != null) Geo.distance(o.lat, o.lon, fix.lat, fix.lon) else null
        val estM = sm?.let { if (it > RssiCalibration.SATURATION_DBM) null else calibration.distanceFrom(it) }
        val grad = gradient.estimate(calibration.sigmaR)
        // Тренд по тренду RSSI за последние сэмплы (как в HTML: сравнение конца и начала окна)
        val trend = when {
            grad == null || grad.baseM < 10.0 -> "STEADY"
            grad.deltaDb > 1.0 -> "APPROACH"
            grad.deltaDb < -1.0 -> "RECEDE"
            else -> "STEADY"
        }
        val qs = sm?.let { ((it + 120.0) / 70.0).coerceIn(0.0, 1.0) } ?: 0.0
        val qd = (dist ?: estM)?.let { d ->
            (1.0 - kotlin.math.log10(max(d, 6.0)) / kotlin.math.log10(250.0)).coerceIn(0.0, 1.0)
        } ?: qs
        val quality = if (mode == NavMode.FOUND) 1.0 else (qs + qd) / 2.0
        // Тренд: если градиента нет, но есть хотя бы два замера — сравниваем их между собой
        val trend2 = if (grad == null || grad.baseM < 10.0) rssiTrend() else trend

        return NavState(
            mode = mode,
            targetLat = fix?.lat,
            targetLon = fix?.lon,
            distanceM = dist,
            rssiEstM = estM,
            bearingDeg = bearing,
            rssiDb = sm,
            snr = lastSnr,
            quality = quality,
            trend = trend2,
            deltaDb = deltaDb,
            gradientReliable = grad?.reliable == true,
            beaconSigmaM = fix?.sigmaM,
            beaconAgeS = fix?.ageS,
            wedgeBearing = wedgeBearing,
            scanPhase = scan.phase.name,
            scanProgressDeg = scan.progressDeg,
            scanBearing = scan.result?.bearingDeg,
            scanFilledBins = scan.filledBins(),
            rayFixLat = raySolution?.lat,
            rayFixLon = raySolution?.lon,
            rayFixSigmaM = raySolution?.sigmaMajorM,
            advice = adviceText,
        )
    }

    companion object {
        /** Радиус, внутри которого градиент на всенаправленных ещё что-то знает. */
        const val GRADIENT_CONE_M = 250.0

        /** Сколько сглаженных замеров в окне «приближаюсь/удаляюсь» без градиента. */
        const val TREND_WINDOW = 6

        /** Окно медианы перед EMA (нечётное). */
        const val RAW_WINDOW = 3

        /** Точность собственного фикса для навигации, м; выше — «грубый» (cell/Wi-Fi). */
        const val MAX_OWN_ACCURACY_M = 150.0

        /** Гистерезис порога CLOSE, дБ (защита от дёргания режимов на шумящем RSSI). */
        const val CLOSE_HYSTERESIS_DB = 4.0
    }
}

