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

    var headingDeg: Double? = null
        private set

    private val smoother = RssiSmoother()
    private val gradient = GradientTracker()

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

    fun setHeading(deg: Double) { headingDeg = deg }

    fun onOwnFix(f: OwnFix) {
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
        smoothedRssi = null
        lastSnr = null
        mode = NavMode.COLD
        bearing = null
        deltaDb = null
        deltaFailStreak = 0
        wedgeBearing = null
        lastSamplePathM = Double.NaN
        rssiHistory.clear()
    }

    fun onSample(s: MeshSample, nowMs: Long = System.currentTimeMillis()) {
        if (s.nodeNum.toLong() != selectedNode) return
        // Не наш канал геометрии и не прямые замеры — в фильтр не берём
        if (s.viaMqtt) return
        if (s.hops > 0) {
            lastHopCount++
            return
        }
        val rssi = s.rssiDb ?: return
        smoothedRssi = smoother.step(rssi.toDouble())
        s.snr?.let { lastSnr = it }

        // Пеленг телом-экраном: косим каждый замер
        headingDeg?.let { h -> scan.sample(h, rssi.toDouble()) }

        // Координаты маяка (если пришли и валидны)
        s.position?.let { beacon.accept(it, nowMs) }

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
                // Теневой клин: шаг в сторону X уронил RSSI ≥ 3 дБ
                gradient.detectShadowDrop()?.let { dropBrg ->
                    wedgeBearing = (dropBrg + 180.0) % 360.0 // цель точно НЕ в этой полуплоскости…
                    // …точнее: клин — за направлением движения; храним направление «-away»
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
        val prevMode = mode
        mode = when {
            sm == null -> NavMode.COLD
            // SX1262 насыщается около -40 дБм: цель рядом, дистанция по сигналу meaningless
            dist != null && dist < 15.0 && sm >= RssiCalibration.SATURATION_DBM - 5.0 -> NavMode.FOUND
            sm >= RssiCalibration.CLOSE_DBM -> NavMode.CLOSE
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
            // Скан 360° дал пик — верим ему в ближней зоне
            scan.result != null && scan.result!!.confidence > 0.3 ->
                return scan.result!!.bearingDeg
            grad != null && grad.reliable -> {
                // Конус градиента на всенаправленных: ~250 м
                val range = estM ?: dist ?: Double.MAX_VALUE
                if (range <= GRADIENT_CONE_M) {
                    // Теневой клин否决: если пеленг градиента смотрит в «запретную»
                    // полуплоскость — разворачиваем и помечаем в совете
                    val w = wedgeBearing
                    if (w != null && Geo.angularDistance(grad.bearingDeg, w) < 90.0) {
                        return (grad.bearingDeg + 180.0) % 360.0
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
        if (mode == NavMode.FOUND) return "ЦЕЛЬ ОБНАРУЖЕНА — осматривайтесь визуально"
        if (mode == NavMode.CLOSE) {
            val sb = if (scan.phase == Scan360.Phase.RUNNING)
                " СКАН 360°: ${scan.progressDeg.toInt()}°" else ""
            return "БЛИЖНЯЯ ЗОНА — змейка ±2 м, «шаг-и-сравнение».$sb"
        }
        when (mode) {
            NavMode.GO_TO -> {
                if (fails >= 2) return "GPS маяка противоречит сигналу (Δ=" +
                    (delta?.let { "%.0f".format(it) } ?: "—") + " дБ) — перехожу на градиент"
                val sig = fix?.sigmaM?.let { " ±%.0f м".format(it) } ?: ""
                return "ИДИТЕ К ТОЧКЕ GPS маяка (сигма$sig). RSSI — валидатор."
            }
            NavMode.GRADIENT -> {
                val g = if (grad?.reliable == true)
                    "градиент достоверен (Δ${"%.1f".format(grad.deltaDb)} дБ / ${grad.baseM.toInt()} м)"
                else "копите путь: нужно ≥25 м выборки для градиента"
                return "ГРАДИЕНТ: $g. Двигайтесь по прямой 50–100 м."
            }
            else -> {
                beacon.lastRejectReason?.let { return "COLD: $it. Пеленг по градиенту — только внутри ~250 м." }
                return "COLD: координат маяка нет. Ходите квадратом/спиралью, следите за RSSI."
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
            advice = adviceText,
        )
    }

    companion object {
        /** Радиус, внутри которого градиент на всенаправленных ещё что-то знает. */
        const val GRADIENT_CONE_M = 250.0

        /** Сколько сглаженных замеров в окне «приближаюсь/удаляюсь» без градиента. */
        const val TREND_WINDOW = 6
    }
}

