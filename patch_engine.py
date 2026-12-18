import io

p = "app/src/main/java/com/example/loranav/core/NavigatorEngine.kt"
s = io.open(p, encoding="utf-8").read()

# ── 1) поле scan: параметризуемый, старт через startScan360 ──
old = "    val scan = Scan360()"
new = """    /**
     * Скан «тело-экран»: два прогона одного Scan360 — COARSE (45°, полный круг,
     * антипод замерен → gate работает) затем REFINE (10° на ±45° вокруг пика).
     * Прогоняется сервисом: engine.tick() вызывает scan.tick() и двигает фазы.
     */
    private var scan = Scan360(Scan360.Config(sectorDeg = 45.0, dwellMs = 30_000))"""
assert old in s, "scan field"
s = s.replace(old, new, 1)

# ── 2) intake: гладкая формула S + onPacket ──
old = """        // Медиана-3 перед EMA: уровень около насыщения (устройства рядом) шумит
        // на ±10–15 дБ, одиночный всплеск не должен дёргать шкалу и режимы.
        val compositeS = if (s.snr == null) rssi.toDouble()
            else maxOf(rssi.toDouble(), -120.0 + s.snr!!)
        s.snr?.let { lastSnr = it }
        rawWindow.addLast(compositeS)
        while (rawWindow.size > RAW_WINDOW) rawWindow.removeFirst()
        val median = rawWindow.sorted().let { it[it.size / 2] }
        smoothedRssi = smoother.step(median)

        // Пеленг телом-экраном: косим каждый замер; завершённый скан становится лучом.
        // dtSec — время с прошлого замеров (для темпа вращения в подсказках Скан-360°).
        if (headingDeg == null) {
            Log.w(TAG, "scan: НЕТ азимута компаса (headingDeg=null) — сэмпл НЕ попадёт в скан")
        }
        headingDeg?.let { h ->
            val wasDone = scan.phase == Scan360.Phase.DONE
            val dtSec = if (lastSampleMs > 0L) (nowMs - lastSampleMs) / 1000.0 else 0.0
            lastSampleMs = nowMs
            scan.sample(h, compositeS, dtSec)
            /* Диагностика Скан-360°: почему бины не копятся. Log.w — виден на
               любой прошивке. Пишем каждый сэмпл (их немного: раз в 4 с). */
            if (scan.phase == Scan360.Phase.RUNNING) {
                Log.w(
                    TAG,
                    "scan360: h=${"%.0f".format(h)} rssi=$rssi dt=${"%.1f".format(dtSec)}s | " +
                        "бины ${scan.lastFilledBins}/18 сектор=${scan.lastPending} " +
                        "темп=${"%.0f".format(scan.rotationRateDegPerSec)} " +
                        "цель=${scan.nextBinBearingDeg?.let { "%.0f".format(it) } ?: "-"} " +
                        "всегоСэмплов=${scan.lastSamples}",
                )
            }
            if (!wasDone && scan.phase == Scan360.Phase.DONE) onScanFinished()
        }"""
new = """        // Истинная мощность сигнала S из (RSSI, SNR): гладкая формула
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
            val wasDone = false
            scan.onPacket(nowMs, sTrue)
            if (wasDone) onScanFinished()
            Log.w(TAG, "scan360: пакет S=${"%.1f".format(sTrue)} бины=${scan.filledBins()}")
        }"""
assert old in s, "intake block"
s = s.replace(old, new, 1)

# ── 3) startScan360 / stopScan360 + tick-прогон + auto-refine ──
old = """    /** Периодический пересчёт (старение фикса маяка и т.п.). */
    fun tick(nowMs: Long = System.currentTimeMillis()) = recompute(nowMs)"""
new = """    /** Запустить скан: COARSE 45° полный круг (см. поле [scan]). */
    fun startScan360(nowMs: Long = System.currentTimeMillis()) {
        scan = Scan360(Scan360.Config(sectorDeg = 45.0, dwellMs = 30_000))
        coarseResult = null
        scan.start(nowMs)
    }

    /** Остановить скан вручную: считает по накопленному (gate может быть LOW). */
    fun stopScan360(): Scan360.Result? = scan.finish()

    /** Результат coarse-прогона (подтверждение антипода для refine-пеленга). */
    private var coarseResult: Scan360.Result? = null

    /** Текущий Prompt скана для UI (null — скан не идёт). */
    var scanPrompt: Scan360.Prompt? = null
        private set

    /**
     * Прогон скана: тик + авто-переход COARSE→REFINE (gate coarse ≥ MEDIUM)
     * и завершение REFINE в луч RayFix. Вызывается из сервис-тикера 1 Гц.
     */
    private fun tickScan(nowMs: Long) {
        if (scan.phase != Scan360.Phase.RUNNING) { scanPrompt = null; return }
        val prompt = scan.tick(nowMs)
        scanPrompt = prompt
        if (scan.phase == Scan360.Phase.DONE) {
            val r = scan.result
            if (r != null && coarseResult == null && r.gate != Scan360.Gate.LOW) {
                // COARSE завершён: фиксируем подтверждение и уходим в REFINE
                coarseResult = r
                onScanFinished()
                scan = Scan360(Scan360.refineConfig(r, sectorDeg = 10.0))
                scan.start(nowMs)
            } else {
                onScanFinished()
            }
        }
    }

    /** Периодический пересчёт (старение фикса маяка и т.п.). */
    fun tick(nowMs: Long = System.currentTimeMillis()) {
        tickScan(nowMs)
        recompute(nowMs)
    }"""
assert old in s, "tick"
s = s.replace(old, new, 1)

# ── 4) computeBearing: RUNNING → target из prompt; HIGH → скан-пеленг ──
old = """        if (scan.phase == Scan360.Phase.RUNNING) {
            return scan.nextBinBearingDeg
        }"""
new = """        if (scan.phase == Scan360.Phase.RUNNING) {
            return scanPrompt?.targetDeg
        }"""
assert old in s, "computeBearing RUNNING"
s = s.replace(old, new, 1)

old = """            // Скан 360° дал пик — показываем bearing только при HIGH-вороте
            // (пик−антипод ≥8 дБ И пик−соседи ≥3 дБ): не выдавать направление
            // по одному пику. С недостоверным компасом пеленг по скану запрещён.
            scan.result != null &&
                scan.result!!.gate == Scan360.Gate.HIGH && !headingFusionUnreliable ->
                return scan.result!!.bearingDeg"""
new = """            // Скан 360° дал пик — показываем bearing только при HIGH-вороте
            // (пик−антипод ≥8 дБ И пик−БОКА ±90° ≥3 дБ): не выдавать направление
            // по одному пику. Приоритет: refine-пеленг, иначе coarse-подтверждение.
            // С недостоверным компасом пеленг по скану запрещён.
            scan.result != null &&
                scan.result!!.gate == Scan360.Gate.HIGH && !headingFusionUnreliable ->
                return scan.result!!.bearingDeg
            coarseResult != null &&
                coarseResult!!.gate == Scan360.Gate.HIGH && !headingFusionUnreliable ->
                return coarseResult!!.bearingDeg"""
assert old in s, "computeBearing HIGH"
s = s.replace(old, new, 1)

# ── 5) buildAdvice CLOSE: scan RUNNING hint ──
old = """                Scan360.Phase.RUNNING ->
                    " СКАН 360°: бины ${scan.filledBins()}/${Scan360.MIN_FILLED_BINS}. " +
                        "Поворачивайтесь по секторам и ЗАМИРАЙТЕ на 30–40 с в каждом — " +
                        "усредняем RSSI стоя. Телефон держите горизонтально в вытянутой руке."
                else -> ""
            }
            return "БЛИЖНЯЯ ЗОНА — змейка ±2 м, «шаг-и-сравнение».$sb$ownNote\""""
new = """                Scan360.Phase.RUNNING ->
                    " СКАН 360°: сектор ${scanPrompt?.targetDeg?.let { "%.0f".format(it) } ?: "—"}°, " +
                        "бины ${scan.filledBins()}. ЗАМИРАЙТЕ по стрелке — копим уровни стоя." +
                        (scanPrompt?.note?.let { " $it" } ?: "")
                else -> ""
            }
            return "БЛИЖНЯЯ ЗОНА — змейка ±2 м, «шаг-и-сравнение».$sb$ownNote\""""
assert old in s, "advice CLOSE scan"
s = s.replace(old, new, 1)

# ── 6) blindAdviceText scanHint ──
old = """        val scanHint = when (scan.phase) {
            Scan360.Phase.RUNNING ->
                " [СКАН 360°: бины ${scan.filledBins()}/${Scan360.MIN_FILLED_BINS}, " +
                    "пройдено ${scan.progressDeg.toInt()}° — ${scan.paceHint()}"
            Scan360.Phase.DONE -> scan.result?.let { r ->
                when (r.gate) {
                    Scan360.Gate.HIGH -> " [ПЕЛЕНГ УВЕРЕННЫЙ: контраст ${"%.0f".format(r.peakAntipodeDb)} дБ]"
                    Scan360.Gate.MEDIUM -> " [ПЕЛЕНГ СЛАБЫЙ: контраст ${"%.0f".format(r.peakAntipodeDb)} дБ — повторите скан с другой точки]"
                    Scan360.Gate.LOW -> " [УВЕРЕННОСТЬ НИЗКАЯ: контраст не доказан — доберите пакеты или смените точку]"
                }
            } ?: ""
            else -> ""
        }
        return base + scanHint + ownNote"""
new = """        val scanHint = when (scan.phase) {
            Scan360.Phase.RUNNING ->
                " [СКАН 360°: бины ${scan.filledBins()}, цель ${scanPrompt?.targetDeg?.let { "%.0f".format(it) } ?: "—"}°" +
                    (scanPrompt?.note?.let { " — $it" } ?: "")
            Scan360.Phase.DONE -> scan.result?.let { r -> gateHint(r) } ?: ""
            else -> ""
        }
        return base + scanHint + ownNote"""
assert old in s, "blind scanHint"
s = s.replace(old, new, 1)

# helper gateHint — добавляем перед state()
old = "    fun state(): NavState {"
new = """    /** Пояснение ворота уверенности для advice (пеленг показываем только при HIGH). */
    private fun gateHint(r: Scan360.Result): String = when (r.gate) {
        Scan360.Gate.HIGH -> " [ПЕЛЕНГ УВЕРЕННЫЙ: антипод ${r.peakAntipodeDb?.let { "%.0f".format(it) } ?: "—"} дБ, σ≈${"%.0f".format(r.sigmaDeg)}°]"
        Scan360.Gate.MEDIUM -> " [ПЕЛЕНГ СЛАБЫЙ: контраст не доказан — повторите скан с другой точки]"
        Scan360.Gate.LOW -> " [УВЕРЕННОСТЬ НИЗКАЯ: доберите пакеты в секторах или смените точку]"
    }

    fun state(): NavState {"""
assert old in s, "state()"
s = s.replace(old, new, 1)

# ── 7) state(): scan-поля NavState ──
old = """            scanPhase = scan.phase.name,
            scanProgressDeg = scan.progressDeg,
            scanBearing = scan.result?.bearingDeg,
            scanFilledBins = scan.filledBins(),"""
new = """            scanPhase = scan.phase.name,
            scanProgressDeg = 0.0,
            scanBearing = scan.result?.bearingDeg ?: coarseResult?.bearingDeg,
            scanFilledBins = scan.filledBins(),"""
assert old in s, "state scanPhase"
s = s.replace(old, new, 1)

old = """            scanPaceHint = if (scan.phase == Scan360.Phase.RUNNING) scan.paceHint() else null,
            /* «Стоп-и-смотри»: целевой азимут ближайшего пустого бина — WebView
               ведёт на него стрелку компаса вместо пеленга на маяк. */
            scanTargetBearingDeg = scan.nextBinBearingDeg,
            /* Диагностика в UI: видно, доходят ли сэмплы до сканера и копится ли
               сектор. На прошивках с урезанными debug-логами это единственный
               способ отладки без подключения к logcat. */
            scanDiag = if (scan.phase == Scan360.Phase.RUNNING) {
                "сэмплов=${scan.lastSamples} в секторе=${scan.lastPending} " +
                    "азимут=${headingDeg?.let { "%.0f".format(it) } ?: "нет"}° " +
                    "бины=${scan.lastFilledBins}/${Scan360.MIN_FILLED_BINS} " +
                    "(нужно ≥${Scan360.MIN_SAMPLES_PER_BIN} пакета в секторе)"
            } else null,"""
new = """            scanPaceHint = scanPrompt?.note?.ifEmpty { null },
            /* «Стоп-и-смотри»: целевой азимут текущего сектора — WebView ведёт
               на него стрелку компаса вместо пеленга на маяк. */
            scanTargetBearingDeg = scanPrompt?.targetDeg,
            /* Диагностика в UI: сектор, dwell, бины, gate coarse/refine. */
            scanDiag = if (scan.phase == Scan360.Phase.RUNNING) {
                "сектор=${scanPrompt?.sector} бины=${scan.filledBins()} " +
                    "дwell=${scanPrompt?.dwellLeftMs ?: 0}с " +
                    "(коarse→refine, ${"%.0f".format(scan.cfg.sectorDeg)}°/сектор)"
            } else scan.result?.let { r ->
                "gate=${r.gate} σ≈${"%.0f".format(r.sigmaDeg)}° бины=${r.filledBins}" +
                    (coarseResult?.let { c -> " (коarse: ${c.gate}, ${"%.0f".format(c.bearingDeg)}°)" } ?: "")
            },"""
assert old in s, "state scanDiag"
s = s.replace(old, new, 1)

# ── 8) resetForNode: отмена скана ──
old = "        scan.cancel()"
new = "        scan.cancel()\n        scanPrompt = null\n        coarseResult = null"
assert old in s, "resetForNode"
s = s.replace(old, new, 1)

io.open(p, "w", encoding="utf-8").write(s)
print("engine patched")