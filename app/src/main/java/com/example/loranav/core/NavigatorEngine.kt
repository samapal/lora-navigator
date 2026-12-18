package com.example.loranav.core

import android.util.Log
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
    /**
     * Скан «тело-экран»: СВОБОДНЫЙ оборот (opportunistic binning) + пеленг
     * из взвешенного МНК-фита косинусоиды по всему кругу (см. [Scan360]).
     * Прогоняется сервисом: engine.tick() вызывает scan.tick(); после DONE
     * стрелка ведёт на φ результата — REFINE больше нет (точность даёт
     * движение: градиент/RayFix).
     */
    private var scan = Scan360(
        Scan360.Config(
            sectorDeg = 45.0,
            minSamplesPerBin = 2,
            saturateDb = RssiCalibration.SATURATION_DBM + 2.0,
        ),
    )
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

    /** Слепой поиск по уровню сигнала (без GPS маяка): азимут + фаза для UI. */
    private val blindLocator = BlindLocator()

    /**
     * true — принудительный слепой режим: азимут ведётся по сигналу/сканам,
     * GPS-координаты маяка игнорируются (кнопка «ПОИСК БЕЗ КООРДИНАТ»).
     */
    var blindMode: Boolean = false
        private set

    /** Фаза слепого поиска для UI/подсказок (null — слепой режим не активен). */
    var blindPhase: BlindLocator.Phase? = null
        private set

    /** Оценка дистанции слепым поиском, м (null — не оценивается). */
    var blindEstDistanceM: Double? = null
        private set

    /** Пояснение слепого поиска («сделайте скан», «идите змейкой» …). */
    var blindNote: String = ""
        private set

    /** Причина abort скана (насыщение/пропали пакеты) — для advice; чистится при старте. */
    var scanAbortReason: String? = null
        private set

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

    /** Момент последнего замеров RSSI (мс) — для темпа вращения в Scan360. */
    private var lastSampleMs = 0L

    /** Момент добавления последнего градиент-луча в rayFix — рейт-лимит. */
    private var lastGradientRayMs = 0L

    fun setHeading(deg: Double, fusionIsGame: Boolean = false) {
        headingDeg = deg
        headingFusionUnreliable = fusionIsGame
    }

    /** Азимут в кольцо скана (интерполяция heading в момент приёма пакета). */
    fun scanOnHeading(tsMs: Long, deg: Double) = scan.onHeading(tsMs, deg)

    /** Идёт ли сейчас прогон скана (для ускоренного пинга в сервисе). */
    val scanRunning: Boolean get() = scan.phase == Scan360.Phase.RUNNING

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
        scanPrompt = null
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
        lastSampleMs = 0L
        rssiHistory.clear()
        blindPhase = null
        blindEstDistanceM = null
        blindNote = ""
        scanAbortReason = null
        // Смена маяка = другая картина круга: пассивное окно чистое.
        if (!blindMode) scan.stopCollecting()
    }

    /**
     * Включить/выключить слепой режим («ПОИСК БЕЗ КООРДИНАТ»). В klючённом
     * азимут ведётся по сигналу/сканам даже при наличии GPS-координат маяка.
     */
    fun setBlindMode(on: Boolean) {
        blindMode = on
        if (on) {
            // Пассивный сбор «живой модели круга»: бины копятся с каждого
            // пакета маяка (с привязкой к GNSS-фиксу телефона) без СКАН 360.
            // Координаты окна — точка привязки для позиционного старения.
            val o = own
            scan.startCollecting(lat = o?.lat ?: Double.NaN, lon = o?.lon ?: Double.NaN)
        } else {
            scan.stopCollecting()
            blindPhase = null
            blindEstDistanceM = null
            blindNote = ""
        }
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
        /* Диагностика сканера видна в logcat ВСЕГДА (Log.w): на MIUI/LineageOS
           debug-логи приложения режутся политикой прошивки, и Log.d не попадал
           в буфер — диагностика была невидима. */
        if (s.nodeNum.toLong() != selectedNode) {
            if (++offNodePackets % 20 == 0) {
                Log.w(TAG, "scan: пакет node=${s.nodeNum} != выбранный $selectedNode (всего: $offNodePackets)")
            }
            return
        }
        // Не наш канал геометрии и не прямые замеры — в фильтр не берём
        if (s.viaMqtt) {
            Log.w(TAG, "scan: пакет MQTT — в скан не идёт")
            return
        }
        if (s.hops > 0) {
            lastHopCount++
            Log.w(TAG, "scan: hops=${s.hops} — ретрансляция, в скан не идёт")
            return
        }
        val rssi = s.rssiDb ?: run {
            Log.w(TAG, "scan: rx_rssi отсутствует (сентинел/мусор) — в скан не идёт")
            return
        }
        // Истинная мощность сигнала S из (RSSI, SNR): гладкая формула
        // S = RSSI − 10·log10(1 + 10^(−SNR/10)). У пола (SNR<0) сырой RSSI
        // застревает на шуме, а S продолжает падать — range ниже пола реален.
        val sTrue = SignalMath.trueSignalDbm(rssi, s.snr, SignalMath.LONG_FAST.second)
        s.snr?.let { lastSnr = it }
        // Медиана-3 перед EMA: одиночный всплеск не должен дёргать шкалу и режимы.
        rawWindow.addLast(sTrue)
        while (rawWindow.size > RAW_WINDOW) rawWindow.removeFirst()
        val median = rawWindow.sorted().let { it[it.size / 2] }
        smoothedRssi = smoother.step(median)

        // Пакет → замер в сектор скана (атрибуция по heading в момент приёма,
        // интерполяция по кольцу азимута). Завершённый прогон становится лучом.
        if (scan.phase == Scan360.Phase.RUNNING) {
            scan.onPacket(nowMs, sTrue, s.packetId)
            // Насыщение: сэмпл «прокалывается» (не в бин) — сам по себе не
            // abort. Непрерывно ≥ satAbortN подряд → цель в зоне насыщения,
            // прерываем с честной причиной (молоть мусор бессмысленно).
            if (scan.inSaturationZone) {
                scan.abort(
                    "насыщение приёмника (S≥${"%.0f".format(RssiCalibration.SATURATION_DBM - 5.0)} дБм) — " +
                        "цель слишком близко, отойдите 50–100 м или шаг-и-сравнение",
                )
                scanAbortReason = scan.abortReason
                scanPrompt = null
            } else {
                Log.w(
                    TAG,
                    "scan360: пакет node=${s.nodeNum} port=${s.portNum} id=${s.packetId} " +
                        "hops=${s.hops} rssi=${s.rssiDb} snr=${s.snr} S=${"%.1f".format(sTrue)} " +
                        "бины=${scan.filledBins()}/${scan.binCount} rej=${scan.rejectedCount} sat=${scan.saturatedCount}",
                )
            }
        } else if (scan.collecting && own != null) {
            /* Пассивный сбор «живой модели круга» (ПОИСК БЕЗ КООРДИНАТ):
               каждый пакет маяка — замер в бин по курсу, привязанный к
               текущему GNSS-фиксу телефона (own != null: без спутниковой
               фиксации бин без координат бесполезен — не кладём).
               Именно эта привязка «пакет × курс × координаты» давала
               раньше постоянные обращения к GPS при слепом поиске. */
            scan.onPacket(nowMs, sTrue, s.packetId)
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
                // Reliable-градиент → луч в RayFix (координаты цели появляются
                // из самой ходьбы, без ручного СКАН). Малый вес 0.3: градиент
                // шумнее скана; рейт-лимит 30 с — один луч на отрезок пути,
                // иначе лучи из одной точки вырождают пересечение.
                val g = gradient.estimate(calibration.sigmaR)
                if (g != null && g.reliable && nowMs - lastGradientRayMs > GRADIENT_RAY_INTERVAL_MS) {
                    lastGradientRayMs = nowMs
                    rayFix.add(
                        RayFix.Ray(
                            lat = o.lat,
                            lon = o.lon,
                            bearingDeg = g.bearingDeg,
                            confidence = 0.3,
                            timeSec = nowMs / 1000L,
                        ),
                    )
                    originLat?.let { oLat -> originLon?.let { oLon -> raySolution = rayFix.estimate(oLat, oLon) } }
                    Log.w(TAG, "gradient-ray: φ=${"%.0f".format(g.bearingDeg)}° база=${g.baseM.toInt()} м Δ=${"%.1f".format(g.deltaDb)} дБ — лучей=${rayFix.size()}")
                }
            }
        }
        recompute(nowMs)
    }

    /** Запустить скан: свободный оборот, МНК-фит по всему кругу (см. [scan]). */
    fun startScan360(nowMs: Long = System.currentTimeMillis()) {
        /* Приоритет 0: в зоне насыщения (цель в десятках метров) скан физически
           не работает — диаграмма плоская, RSSI/SNR прыгают на ±10 дБ. Отказ
           вместо вида: advice «отойдите 50–100 м / шаг-и-сравнение». */
        val sm = smoothedRssi
        if (sm != null && sm >= RssiCalibration.SATURATION_DBM - 5.0) {
            scanAbortReason =
                "Цель слишком близко для СКАН 360 (S=${"%.0f".format(sm)} дБм — насыщение): " +
                    "отойдите 50–100 м или используйте «шаг-и-сравнение» змейкой ±2 м."
            Log.w(TAG, "scan360: отказ — насыщение S=${"%.1f".format(sm)}")
            return
        }
        scan = Scan360(
            Scan360.Config(
                sectorDeg = 45.0,
                minSamplesPerBin = 2,
                saturateDb = RssiCalibration.SATURATION_DBM + 2.0,
            ),
        )
        scanAbortReason = null
        scan.start(nowMs)
        // Ручной прогон имеет приоритет: пассивное окно чистое, пока идёт
        // скан (сбор возобновится сам после finish — collecting не сбрасываем).
        scan.stopCollecting(nowMs)
        // Синхронизация blindPhase: во время RUNNING advice НЕ печатает
        // «направление ещё не определено» (чинит мерцание ПОИСК ПО СИГНАЛУ).
        if (blindMode || blindActive()) blindPhase = BlindLocator.Phase.NEEDS_SCAN
        Log.w(TAG, "scan360: старт свободного оборота (45°/бин, МНК-фит, saturate=${"%.0f".format(RssiCalibration.SATURATION_DBM + 2.0)} дБм)")
    }

    /** Остановить скан вручную: считает по накопленному (gate может быть LOW). */
    fun stopScan360(): Scan360.Result? = scan.finish()

    /** Текущий Prompt скана для UI (null — скан не идёт). */
    var scanPrompt: Scan360.Prompt? = null
        private set

    /**
     * Прогон скана: тик + завершение в луч RayFix. DONE → сразу
     * onScanFinished(): стрелка ведёт на φ результата немедленно,
     * REFINE-прогона больше нет. Вызывается из сервис-тикера 1 Гц.
     */
    private fun tickScan(nowMs: Long) {
        if (scan.phase != Scan360.Phase.RUNNING) {
            // Пассивное окно («живая модель круга», blind-режим): тик
            // публикует живой фит в scan.result (passive=true) или гасит
            // его при тонком покрытии; фаза скана при этом не меняется.
            if (scan.collecting) scan.tick(nowMs)
            // Scan360 мог сам сделать abort (пропали пакеты/пустой фит) —
            // ловим причину и пробрасываем в UI (scanAbortReason).
            scan.abortReason?.let { r ->
                scanAbortReason = r
                Log.w(TAG, "scan360: abort — $r")
            }
            scanPrompt = null; return
        }
        val prompt = scan.tick(nowMs)
        scanPrompt = prompt
        if (scan.phase == Scan360.Phase.IDLE && scan.abortReason != null) {
            // abort внутри tick (таймаут без пакетов / вырожденный фит) —
            // фиксируем и гасим промпт; UI показывает причину.
            scanAbortReason = scan.abortReason
            scanPrompt = null
            return
        }
        if (scan.phase == Scan360.Phase.DONE) {
            scan.result?.let { r ->
                Log.w(TAG, "scan360: DONE (gate=${r.gate}, φ=${"%.0f".format(r.bearingDeg)}°, σ≈${"%.0f".format(r.sigmaDeg)}°, depth=${"%.1f".format(r.depthDb)} дБ)")
            }
            // DONE → луч RayFix; стрелка из scanBearing появится в recompute.
            onScanFinished()
            /* Ручной прогон закончился: в blind-режиме пассивный сбор
               («живая модель круга») ПРОДОЛЖАЕТСЯ на накопленных бинах —
               keepResult=true: результат DONE и бины НЕ сбрасываются,
               стрелка не гаснет после финиша скана; новые пакеты лишь
               уточняют φ живой модели. */
            if (blindMode) {
                val o2 = own
                scan.startCollecting(
                    nowMs,
                    keepResult = true,
                    lat = o2?.lat ?: Double.NaN,
                    lon = o2?.lon ?: Double.NaN,
                )
            }
        }
    }

    /** Периодический пересчёт (старение фикса маяка и т.п.). */
    fun tick(nowMs: Long = System.currentTimeMillis()) {
        tickScan(nowMs)
        recompute(nowMs)
    }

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
        // Слепой поиск по сигналу: фаза/azo/note для UI и подсказок. Активен,
        // когда включён blindMode ИЛИ у маяка нет достоверного GPS-фикса.
        updateBlind(mode, fix, grad, estM)

        adviceText = buildAdvice(mode, prevMode, fix, dist, estM, sm, grad, deltaDb, deltaFailStreak)
    }

    /**
     * Пересчитать слепую фазу/азимут/пояснение. Вызывается каждый recompute.
     * В klючённом blindMode GPS-фикс маяка намеренно игнорируется.
     */
    private fun updateBlind(
        mode: NavMode,
        fix: BeaconTracker.BeaconFix?,
        grad: GradientTracker.Gradient?,
        estM: Double?,
    ) {
        val blindActive = blindMode || (fix == null || fix.sigmaM > 400.0)
        if (!blindActive) {
            blindPhase = null
            blindEstDistanceM = null
            blindNote = ""
            return
        }
        val o = own
        val scanR = scan.result
        val rec = blindLocator.recommend(
            scanBearing = scanR?.bearingDeg,
            scanConfidence = scanR?.confidence ?: 0.0,
            gradientBearing = grad?.bearingDeg,
            gradientReliable = grad?.reliable == true && !headingFusionUnreliable,
            smoothedRssi = smoothedRssi,
            rssiEstM = estM,
            headingDeg = headingDeg,
        )
        blindPhase = rec.phase
        blindEstDistanceM = rec.estDistanceM
        blindNote = rec.note
        // Приоритет слепых направлений: живой пик/модель скана > оценка
        // пересечения лучей > градиент. FOUND (цель рядом) — стрелку не ведём.
        /* Идёт Скан-360°: стрелку держит computeBearing (целевой бин) —
           слепой поиск её сейчас не подменяет, иначе пользователь получал бы
           две конкурирующие команды одновременно. */
        if (mode != NavMode.FOUND && scan.phase != Scan360.Phase.RUNNING) {
            /* evaluate=true — стрелку ведёт только живая модель круга
               (scan.result; rec.bearingDeg внутри recommend берёт именно её).
               raySolution намеренно ниже: старый пересчёт лучей при базе <20°
               вырожденный, и раньше он ПЕРЕБИВАЛ φ скана — стрелка прыгала
               после DONE. Теперь: скан-направление > лучи > градиент. */
            val fixBrg = o?.let {
                blindLocator.bearingToFix(it.lat, it.lon, raySolution, evaluate = false)
            }
            bearing = fixBrg ?: rec.bearingDeg
        }
    }

    private fun computeBearing(
        mode: NavMode,
        fix: BeaconTracker.BeaconFix?,
        dist: Double?,
        grad: GradientTracker.Gradient?,
        estM: Double?,
    ): Double? {
        /* «Стоп-и-смотри» Скан-360°: пока скан идёт, стрелка ведёт НЕ на маяк,
           а на центр ближайшего незаполненного бина — пользователь поворачивается
           вместе с телефоном/пеленгатором и замирает, когда стрелка встанет.
           Авто-отключение режима — при полном покрытии (Scan360.finish). */
        if (scan.phase == Scan360.Phase.RUNNING) {
            return scanPrompt?.targetDeg
        }
        val o = own ?: return null
        when {
            mode == NavMode.FOUND -> return null
            mode == NavMode.GO_TO && fix != null ->
                return Geo.bearing(o.lat, o.lon, fix.lat, fix.lon)
            // 2. RayFix дал координаты цели (из сканов ИЛИ градиент-лучей) —
            //    идём к точке пересечения.
            raySolution != null ->
                return Geo.bearing(o.lat, o.lon, raySolution!!.lat, raySolution!!.lon)
            // 3. Градиент — основной пеленг при движении: стрелка РЕАГИРУЕТ
            //    на ходьбу (полевой провал: застывший scan.result перекрывал
            //    живой градиент). Теневой клин по-прежнему вето.
            grad != null && grad.reliable -> {
                val range = estM ?: dist ?: Double.MAX_VALUE
                if (range <= GRADIENT_CONE_M) {
                    val w = wedgeBearing
                    if (w != null && Geo.angularDistance(grad.bearingDeg, w) < 90.0) {
                        return null
                    }
                    return grad.bearingDeg
                }
            }
            // 4. Scan.result — ТОЛЬКО fallback, когда ничего другого нет
            //    (gate ≥ MEDIUM, компас достоверен). Пассивный результат
            //    устаревает: ушли от точки привязки окна на > 20 м — φ
            //    больше не отражает текущую позицию, не ведём стрелку.
            scan.result != null &&
                scan.result!!.gate != Scan360.Gate.LOW && !headingFusionUnreliable &&
                !(scan.result!!.passive && scan.windowStale(o.lat, o.lon)) ->
                return scan.result!!.bearingDeg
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
        /* Приоритет 0: abort скана (насыщение/пропали пакеты) показываем всегда —
           это действие пользователя, а не фоновая деталь. Чистится при старте
           скана и при смене узла. */
        val abortNote = scanAbortReason?.let { " СКАН ПРЕРВАН: $it" } ?: ""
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
                // Честная инструкция добора: RSSI идёт только с пакетом
                // (раз в 12 с), свободный оборот — нормальный темп набора.
                Scan360.Phase.RUNNING ->
                    " СКАН 360°: бины ${scan.filledBins()}/${scan.binCount}, " +
                        "целевой угол ${scanPrompt?.targetDeg?.let { "%.0f".format(it) } ?: "—"}°. " +
                        (scanPrompt?.note ?: "Сделайте свободный оборот.")
                else -> ""
            }
            return "БЛИЖНЯЯ ЗОНА — змейка ±2 м, «шаг-и-сравнение».$sb$abortNote$ownNote"
        }
        // Слепой поиск по сигналу — главный сценарий, когда координат маяка нет.
        // Пошаговый совет важнее прочего: говорим пользователю, ЧТО ДЕЛАТЬ СЕЙЧАС.
        if (blindActive() && mode != NavMode.FOUND) {
            return blindAdviceText(ownNote) + abortNote
        }
        when (mode) {
            NavMode.GO_TO -> {
                if (fails >= 2) return "GPS маяка противоречит сигналу (Δ=" +
                    (delta?.let { "%.0f".format(it) } ?: "—") + " дБ) — перехожу на градиент"
                val sig = fix?.sigmaM?.let { " ±%.0f м".format(it) } ?: ""
                return "ИДИТЕ К ТОЧКЕ GPS маяка (сигма$sig). RSSI — валидатор.$abortNote"
            }
            NavMode.GRADIENT -> {
                // Физика: критерий |∇|·база ≥ 2σ требует пройти ≈ 0.92·d при σ=6 дБ
                val needM = (estM ?: dist)?.let { d -> "%.0f".format(0.92 * d) }
                val baseHint = needM?.let { " (нужно пройти ~$it м)" } ?: ""
                val g = if (grad?.reliable == true)
                    "градиент достоверен (Δ${"%.1f".format(grad.deltaDb)} дБ / ${grad.baseM.toInt()} м)"
                else "копите путь: нужно ≥25 м выборки для градиента$baseHint"
                return "ГРАДИЕНТ: $g. Двигайтесь по прямой 50–100 м, телефон горизонтально в вытянутой руке (хват не менять — поворот корпуса даёт ложные ±5–10 дБ).$abortNote"
            }
            else -> {
                // RayFix: «приблизительные координаты по одному сигналу»
                rayFix.lastRejectReason?.let { return "COLD: скан $it" }
                beacon.lastRejectReason?.let { return "COLD: $it. Пеленг по градиенту — только внутри ~250 м." }
                return "COLD: координат маяка нет. Сделайте 2–3 скана 360° с разных точек (разнос ≥20° по азимуту) — оценка по пересечению лучей.$abortNote"
            }
        }
    }

    /** Активен ли слепой поиск (кнопка или отсутствие GPS-фикса маяка). */
    private fun blindActive(): Boolean =
        blindMode || (beacon.currentFix()?.sigmaM ?: Double.POSITIVE_INFINITY) > 400.0

    /**
     * Пошаговая инструкция слепого поиска: одна конкретная команда на текущий
     * момент (скан → змейка → ближняя зона), с прогрессом скана и темпом.
     */
    private fun blindAdviceText(ownNote: String): String {
        /* Идёт скан: базовая фраза «направление ещё не определено» НЕ
           печатается — она мерцала во время RUNNING (blindPhase lagged за
           scan.start). Подсказка скана — единый источник команд. */
        val base = if (scan.phase == Scan360.Phase.RUNNING) {
            "СКАН 360° ИДЁТ — выполните подсказку под компасом. " +
                "Телефон горизонтально в вытянутой руке."
        } else when (blindPhase) {
            BlindLocator.Phase.NEEDS_SCAN ->
                "ПОИСК ПО СИГНАЛУ: направление ещё не определено. " +
                    "Нажмите СКАН 360° и свободно сделайте 1–2 оборота — " +
                    "бины копятся по принятым пакетам. Телефон горизонтально в вытянутой руке."
            BlindLocator.Phase.FOLLOW_BEARING ->
                "ПОИСК ПО СИГНАЛУ: " + blindNote +
                    " Идите змейкой ±2 м по стрелке, сравнивая уровень после каждого шага. " +
                    "Сигнал растёт — продолжайте; упал — вернитесь и ищите сбоку."
            BlindLocator.Phase.GO_TO_FIX ->
                "ПОИСК ПО СИГНАЛУ: оценка цели по пересечению лучей. " +
                    "Идите к метке на карте;接近目标 — переключитесь на скан/змейку."
            BlindLocator.Phase.CLOSE ->
                "ЦЕЛЬ РЯДОМ — сигнал насыщает приёмник. Осматривайтесь визуально, " +
                    "поворачивайтесь на месте и смотрите максимум уровня."
            null -> "ПОИСК ПО СИГНАЛУ: выберите маяк и дождитесь пакетов."
        }
        val scanHint = when (scan.phase) {
            Scan360.Phase.RUNNING ->
                " [СКАН 360°: бины ${scan.filledBins()}/${scan.binCount}, " +
                    "целевой угол ${scanPrompt?.targetDeg?.let { "%.0f".format(it) } ?: "—"}°" +
                    (scanPrompt?.note?.let { " — $it" } ?: "")
            Scan360.Phase.DONE -> scan.result?.let { r -> gateHint(r) } ?: ""
            else -> ""
        }
        /* Пассивная «живая модель круга»: статус накопления бинов виден
           всегда (и при NEEDS_SCAN, и при FOLLOW_BEARING) — пользователь
           понимает, что сбор идёт сам, без СКАН 360. */
        val passiveHint = if (scan.collecting && scan.phase != Scan360.Phase.RUNNING) {
            if (own == null) {
                " [ПАССИВНЫЙ СБОР ОСТАНОВЛЕН: нет GNSS-фикса телефона — " +
                    "выйдите на открытое место и дождитесь спутников; " +
                    "без координат бины не копятся]"
            } else {
                " [ЖИВАЯ МОДЕЛЬ КРУГА: бины ${scan.filledBins()}/${scan.binCount} — " +
                    "направление уточняется по мере прохода; СКАН 360° не обязателен]"
            }
        } else ""
        return base + scanHint + passiveHint + ownNote
    }

    /** Пояснение ворота уверенности для advice (стрелка при gate ≥ MEDIUM). */
    private fun gateHint(r: Scan360.Result): String = when (r.gate) {
        Scan360.Gate.HIGH -> " [ПЕЛЕНГ УВЕРЕННЫЙ: φ=${"%.0f".format(r.bearingDeg)}°, контраст ${"%.0f".format(2 * r.depthDb)} дБ, σ≈${"%.0f".format(r.sigmaDeg)}°]"
        Scan360.Gate.MEDIUM -> " [ПЕЛЕНГ СЛАБЫЙ: φ=${"%.0f".format(r.bearingDeg)}° — доберите бока/тыл или повторите с другой точки]"
        Scan360.Gate.LOW -> " [УВЕРЕННОСТЬ НИЗКАЯ: доберите бока/тыл или повторите скан с другой точки]"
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
            scanProgressDeg = 0.0,
            scanBearing = scan.result?.bearingDeg,
            scanFilledBins = scan.filledBins(),
            rayFixLat = raySolution?.lat,
            rayFixLon = raySolution?.lon,
            rayFixSigmaM = raySolution?.sigmaMajorM,
            advice = adviceText,
            blindPhase = blindPhase?.name,
            blindMode = blindMode,
            blindEstDistanceM = blindEstDistanceM,
            scanPaceHint = scanPrompt?.note?.ifEmpty { null },
            /* «Стоп-и-смотри»: целевой азимут текущего сектора — WebView ведёт
               на него стрелку компаса вместо пеленга на маяк. */
            scanTargetBearingDeg = scanPrompt?.targetDeg,
            /* Диагностика в UI: бины, сектор добора, gate/σ/depth результата. */
            scanDiag = if (scan.phase == Scan360.Phase.RUNNING) {
                val p = scanPrompt
                val tgt = p?.targetDeg
                val binsStr = scan.filledBins().toString() + "/" + scan.binCount
                val topupStr = if (tgt != null) " добор=" + "%.0f".format(tgt) + "° (" + p!!.sectorSamples + "/" + p.sectorTarget + ")" else ""
                binsStr + topupStr + " (" + "%.0f".format(scan.cfg.sectorDeg) + "°/бин)"
            } else scan.result?.let { r ->
                "gate=${r.gate} φ=${"%.0f".format(r.bearingDeg)}° σ≈${"%.0f".format(r.sigmaDeg)}° " +
                    "depth=${"%.1f".format(r.depthDb)} дБ бины=${r.coveredSectors}/${r.totalSectors}"
            },
            scanAbortReason = scanAbortReason,
            scanBinsTotal = scan.binCount,
            scanRunPhase = if (scan.phase == Scan360.Phase.RUNNING) "FREE" else null,
            /* Пассивное «живое» окно (ПОИСК БЕЗ КООРДИНАТ): диагностика
               накопления бинов; null — сбор выключен. */
            passiveBins = if (scan.collecting) scan.filledBins() else null,
        )
    }

    companion object {
        private const val TAG = "NavigatorEngine"

        /** Пакеты не выбранного узла — для редкой диагностики. */
        private var offNodePackets = 0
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

        /** Рейт-лимит добавления градиент-луча в rayFix, мс. */
        const val GRADIENT_RAY_INTERVAL_MS = 30_000L
    }
}

