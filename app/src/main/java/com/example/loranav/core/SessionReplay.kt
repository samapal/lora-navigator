
package com.example.loranav.core

import kotlin.math.abs

/**
 * v5.3 Section 10: offline replay harness for recorded session JSONL files
 * (filesDir/logs/session-<ts>.jsonl, see [SessionLog]).
 *
 * Purpose: turn a field failure into a number. Session-20261226-190542 ran for
 * over an hour with `own_fix_max_gap_s = 3623` — the GPS subscription died
 * early and nothing in the log said so. This harness computes exactly that
 * metric (plus the flags needed to explain it) from the same lines the field
 * build already writes, so a regression is caught without re-running the field
 * test.
 *
 * v5: the harness grew a second half. [replay] still answers "what happened";
 * [parse] + [simulate] answer "what WOULD the arrow have done", by feeding the
 * reconstructed events back into a real [NavigatorEngine] on the log's own
 * clock ([NavigatorEngine.debugTick]) and reading the arrow at every usable
 * packet. That is the only way to compare the legacy chain against the v5
 * regime arbiter on the SAME data without re-running the field test.
 *
 * The harness is a pure function of the log text: no Android dependencies, no
 * wall-clock reads, JVM-testable. [simulate] is deterministic by construction —
 * events are replayed in `t` order and the engine clock is pinned to `t`.
 *
 * Metrics ([replay]):
 *  - [Report.ownFixMaxGapS]: longest gap between consecutive own fixes while the
 *    beacon kept transmitting (seconds). The 3623 s figure from the failed run.
 *  - [Report.packetCount] / [Report.firstPacketMs] / [Report.lastPacketMs]:
 *    basic session shape.
 *  - [Report.gpsDead]: true when packets kept arriving but no own fix came for
 *    more than [GPS_DEAD_GAP_S] (120 s). The field-failure signature.
 *  - [Report.hotColdTimeMode]: true when the HotCold diagnostic line reports
 *    `mode=TIME` at least once.
 *
 * Metrics ([simulate], §9 acceptance):
 *  - [Report.arrowShareWalking]: share of usable packets on the walking segment
 *    with a non-null arrow.
 *  - [Report.nullArrowCloseFound]: null arrows on usable packets with
 *    mode ∈ {CLOSE, FOUND} — must be ZERO for the v3 column.
 *  - [Report.sourceSwitchesPerMin] / [Report.zoneSwitchesPerMin]: source and
 *    regime churn.
 *  - [Report.bearingJumps120]: bearing jumps > 120° between neighbouring usable
 *    packets.
 *  - [Report.zoneDeviationOver30Share]: in ZONE_GUIDE, share of events whose
 *    arrow deviates ≤ 30° from the reconstructed zone centre.
 *
 * Reconstruction limits (recorded in [Report.assumptions], §9):
 *  - rays and the gradient are NOT reconstructible from the log — both sim
 *    columns run without them, so the comparison is apples-to-apples;
 *  - `spatialFix` is reconstructed deterministically from the log's own
 *    `own=`/`target=` snapshot fields, not by re-running [SpatialLocator].
 */
object SessionReplay {

    /**
     * v5.3 Section 10: gap threshold (seconds) above which a session with live
     * packets but no own fixes is flagged [Report.gpsDead]. 120 s ≈ 10 missed pings.
     */
    const val GPS_DEAD_GAP_S = 120L

    /** §9: a "usable direct packet" is nodeNum && hops == 0 && reject == null. */
    const val USABLE_HOPS = 0

    /** §9: walking segment = usable packets with speed > 0.5 m/s. */
    const val WALKING_SPEED_MPS = 0.5

    /** §9: ZONE_GUIDE arrow accuracy acceptance threshold, degrees. */
    const val ZONE_DEV_THRESHOLD_DEG = 30.0

    /** §9: bearing jump acceptance threshold, degrees. */
    const val BEARING_JUMP_DEG = 120.0

    /**
     * v5.2 test-only: counterfactual flags for [simulateEngine].
     *
     * @param singleWriter production default: the single arrow writer / regime
     *   arbiter is enabled. The flag is read only by [SessionReplay]; production
     *   code always keeps it on.
     */
    data class SimFlags(
        val singleWriter: Boolean = true,
    )

    /**
     * v5.2: per-tick engine replay report for ONE cluster window.
     *
     * [clusterStartMs]/[clusterEndMs] — окно реплея: от первого пакета
     * кластера до последнего + [ACTIVE_WINDOW_TAIL_MS] (вечерний/парковочный
     * кластер; гэпы > [CLUSTER_GAP_MS] разрывают лог на кластеры).
     *
     * [slewViolations] — v5.3 METRIC v5.2.1: sampling-independent. Между
     * последовательными тиками с non-null bearing (b1@t1, b2@t2) учитываются
     * только 0 < dt ≤ [SLEW_MAX_DT_MS] (5 с): rate = Δ/dist × 1000/dt, при
     * rate > [NavigatorEngine.BEARING_MAX_SLEW_DPS] (> 90°/с только при
     * dist > 120°) — violation. Гэпы > 5 с — НЕ violations (тишина — не slew);
     * телепорт через коллапснутый гэп считается отдельно в
     * [teleportsAcrossGap].
     */
    data class EngineReport(
        val flags: SimFlags,
        val slewViolations: Int,
        val flipFlops: Int,
        val nullOscillation: Int,
        val arrowShare: Double?,
        val activeWindowMs: Long,
        val ticks: Int,
        /** v5.3 perf-diagnostics: фактических прогонов сетки SpatialLocator. */
        val spatialRecomputes: Int = 0,
        /** Диагностический счётчик v5.2.1: >120° телепорт через гэп > 5 с. */
        val teleportsAcrossGap: Int = 0,
        val clusterStartMs: Long = 0L,
        val clusterEndMs: Long = 0L,
        /**
         * v5.2.1: последовательность (t, bearing, bearingSource) non-null вывода
         * стрелки внутри активного окна — для отчёта §4 и таксономии v5.3.
         */
        val bearingSeries: List<BearingPoint> = emptyList(),
        /** Packet-oriented series retained for the existing slew metric. */
        val packetBearingSeries: List<BearingPoint> = emptyList(),
        /**
         * v5.6 WP-3: инвариант «стрелка не выпадает из зоны» — число переходов
         * режима ZONE_GUIDE → BOOTSTRAP при АКТИВНОЙ информативной зоне
         * (zoneInformative == true && ownFresh == true на момент перехода).
         * Ровно этот дефект зафиксирован в поле 30.12 (зона была, own был —
         * режим всё равно падал в BOOTSTRAP и стрелка гасла).
         */
        val zoneGuideDrops: Int = 0,
        /** WP-0 spatial-fix snapshot by zero-based packet index. */
        val spatialFixByPacket: Map<Int, com.example.loranav.core.SpatialLocator.Fix?> = emptyMap(),
        /** WP-0: active ticks per regime, including null-bearing ticks. */
        val tickBearingSeries: List<TickBearingPoint> = emptyList(),
        /** WP-0: число активних тиков по режим; null-bearing тики включявы. */
        val regimeTicks: Map<Regime, Int> = emptyMap(),
        /** WP-0: число активnih тиков с non-null bearing. */
        val regimeBearingTicks: Map<Regime, Int> = emptyMap(),
        /** WP-0: топ decision.source per regime; empty for legacy replay. */
        val regimeDecisionSources: Map<Regime, List<Pair<String, Int>>> = emptyMap(),
        /** WP-0: active ZONE_GUIDE ticks with null bearing. */
        val zoneGuideNullBearingTicks: Int = 0,
        /** WP-A: active bearing series size, including null-bearing points. */
        val bearingSeriesSize: Int = 0,
        /** Number of active ticks, including null-bearing points. */
        val activeTickCount: Int = 0,
        /** WP-0: minutes in ZONE_GUIDE during the active window. */
        val zoneMinutes: Double = 0.0,
        /** WP-A: counts and calibration used by the replay diagnostics. */
        val eventCount: Int = 0,
        val packetCount: Int = 0,
        val snapshotCount: Int = 0,
        val calibrationSigmaR: Double? = null,
        val calibrationN: Double? = null,
        val fittedN: Double? = null,
        val firstInformativeRatio: Double? = null,
        val zoneGuideFarTicks: Int = 0,
        val zoneGuideMinDistM: Double? = null,
        val zoneGuideMaxDistM: Double? = null,
        /** WP-B: one row per beacon packet, captured after the packet tick. */
        val packetDiagnostics: List<PacketDiagnostic> = emptyList(),
    )

    /**
     * v5.2.1: одна точка вывода стрелки (тиковый прогон):
     * [t] — сим-время, [bearing] — опубликованный азимут, [source] — источник
     * (null — движок источника не сообщил).
     */
    data class BearingPoint(val t: Long, val bearing: Double?, val source: String?)

    /** WP-0 tick sample; bearing is nullable by design. */
    data class TickBearingPoint(val t: Long, val bearing: Double?, val source: String?)

    /** WP-B: spatial/regime inputs at one usable beacon packet. */
    data class PacketDiagnostic(
        val index: Int,
        val t: Long,
        val distM: Double?,
        val sigmaM: Double?,
        val informative: Boolean,
        val bimodal: Boolean,
        val zoneOk: Boolean,
        val ownFresh: Boolean,
        val fastS: Double?,
        val regime: Regime,
        val decisionSource: String?,
    )

    /**
     * v5.3 §1: разбор сессии на кластеры активности маяка.
     *
     * Кластер — последовательность пакетов, где каждый межпакетный гэп
     * ≤ [CLUSTER_GAP_MS] (30 мин). Метрики и отчёт строятся ПО КЛАСТЕРАМ
     * (вечерний/парковочный): хвосты без пакетов не симулируются вовсе.
     *
     * @return список [clusterStartMs, clusterEndMs]; пусто — пакетов нет.
     */
    fun packetClusters(jsonl: String): List<LongArray> {
        val ts = parse(jsonl).filter { !it.eventRecord }.map { it.t }
        if (ts.isEmpty()) return emptyList()
        val out = ArrayList<LongArray>(2)
        var start = ts[0]
        var prev = ts[0]
        for (t in ts.drop(1)) {
            if (t - prev > CLUSTER_GAP_MS) {
                out += longArrayOf(start, prev)
                start = t
            }
            prev = t
        }
        out += longArrayOf(start, prev)
        return out
    }

    /** Result of replaying one session file. */
    data class Report(
        /** Longest own-fix gap in seconds, or null when fewer than 2 fixes. */
        val ownFixMaxGapS: Long?,
        /** Beacon packets (event != "map-snapshot" and no event key). */
        val packetCount: Int,
        val firstPacketMs: Long?,
        val lastPacketMs: Long?,
        /** true when packets arrived but fixes were absent for > [GPS_DEAD_GAP_S]. */
        val gpsDead: Boolean,
        /** true when the HotCold line reported TIME mode at least once. */
        val hotColdTimeMode: Boolean,
        /** Distinct `mode=` values seen, in first-seen order. */
        val modes: List<String>,

        // ── v5 §9: simulation metrics (null when simulate() was not run) ──
        /** Which column this report describes ("field-log" / "sim-legacy" / "sim-v3"). */
        val column: String = "field-log",
        /** Usable direct packets on the walking segment. */
        val usableWalking: Int = 0,
        /** Share of [usableWalking] with a non-null arrow, 0..1. */
        val arrowShareWalking: Double? = null,
        /** Null arrows on usable packets with mode ∈ {CLOSE, FOUND}. */
        val nullArrowCloseFound: Int = 0,
        /** Source changes per minute on the walking segment. */
        val sourceSwitchesPerMin: Double? = null,
        /** Regime changes per minute on the walking segment. */
        val zoneSwitchesPerMin: Double? = null,
        /**
         * §9: source changes per minute STRICTLY INSIDE ZONE_GUIDE (target ≤ 2.0).
         *
         * Отличается от [sourceSwitchesPerMin] знаменателем и числителем:
         *  - знаменатель — минуты, ПРОВЕДЁННЫЕ В ZONE_GUIDE (а не весь сеанс),
         *    иначе режим, занятый 2 минуты из 34, размазал бы 4 смены по
         *    всему сеансу и метрика выглядела бы приемлемой;
         *  - числитель — смены источника, у которых ОБА конца в ZONE_GUIDE
         *    (переход BOOTSTRAP → ZONE_GUIDE сам по себе не «дрожание» в зоне).
         * null — ZONE_GUIDE в прогоне не встречался.
         */
        val zoneSourceSwitchesPerMin: Double? = null,
        /** Minutes spent in ZONE_GUIDE during the run (denominator of the above). */
        val zoneMinutes: Double? = null,
        /** Source changes counted strictly inside ZONE_GUIDE (numerator). */
        val zoneSourceSwitches: Int = 0,
        /** Bearing jumps > [BEARING_JUMP_DEG] between neighbouring usable packets. */
        val bearingJumps120: Int = 0,
        /** Share of ZONE_GUIDE events within [ZONE_DEV_THRESHOLD_DEG] of the zone centre. */
        val zoneDeviationOver30Share: Double? = null,
        /** Reconstruction assumptions, §9. */
        val assumptions: List<String> = emptyList(),
    ) {
        /** One-line summary for logcat / test failure messages. */
        fun summary(): String = buildString {
            append("own_fix_max_gap_s=").append(ownFixMaxGapS ?: "null")
            append(";packets=").append(packetCount)
            append(";gpsDead=").append(gpsDead)
            append(";hotColdTimeMode=").append(hotColdTimeMode)
            append(";modes=").append(modes)
            if (column != "field-log") {
                append(";column=").append(column)
                append(";arrowShareWalking=").append(pct(arrowShareWalking))
                append(";nullArrowCloseFound=").append(nullArrowCloseFound)
                append(";srcSwitch/min=").append(num(sourceSwitchesPerMin))
                append(";jumps120=").append(bearingJumps120)
            }
        }

        private fun pct(v: Double?): String =
            if (v == null) "n/a" else String.format(java.util.Locale.ROOT, "%.1f%%", v * 100.0)

        private fun num(v: Double?): String =
            if (v == null) "n/a" else String.format(java.util.Locale.ROOT, "%.2f", v)
    }

    /**
     * Replay a session file's contents.
     *
     * @param jsonl full file content (one JSON object per line).
     */
    fun replay(jsonl: String): Report {
        var packetCount = 0
        var firstPacketMs: Long? = null
        var lastPacketMs: Long? = null
        var lastFixMs: Long? = null
        var maxGapS = 0L
        var hotColdTimeMode = false
        val modes = ArrayList<String>(5)

        for (rawLine in jsonl.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val t = readLong(line, "t") ?: continue
            val event = readString(line, "event")

            if (event != null) {
                // Non-packet record: map-snapshot / link-lost / scan-done.
                if (event == "map-snapshot") {
                    val snap = readString(line, "mapSnapshot")
                    if (snap != null && snap.contains("own=") && !snap.contains("own=null")) {
                        // The snapshot carries its own age; the line time IS the fix time.
                        maxGapS = maxGapS.coerceAtLeast(gapS(lastFixMs, t))
                        lastFixMs = t
                    }
                }
                continue
            }

            // Beacon packet line.
            packetCount++
            if (firstPacketMs == null) firstPacketMs = t
            lastPacketMs = t

            // Own fix evidence on a packet: lat/lon are only written when own != null.
            if (readDouble(line, "lat") != null && readDouble(line, "lon") != null) {
                maxGapS = maxGapS.coerceAtLeast(gapS(lastFixMs, t))
                lastFixMs = t
            }

            // HotCold diagnostic: "STATE;mode=MODE;d=…;cells=N".
            val hc = readString(line, "hotCold")
            if (hc != null && hc.contains("mode=TIME")) hotColdTimeMode = true

            readString(line, "mode")?.let { if (it !in modes) modes += it }
        }

        /* v5.3 Section 10: the gap must also be measured from the LAST fix to the
           end of the packet stream. A session whose GPS dies halfway looks
           perfectly healthy if only fix-to-fix gaps are counted — that is exactly
           the session-20261226-190542 shape (fixes stop, packets continue). */
        val trailingGapS = if (lastFixMs != null && lastPacketMs != null) {
            ((lastPacketMs - lastFixMs) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        val maxGap: Long? = if (lastFixMs == null) null else maxOf(maxGapS, trailingGapS)
        val gpsDead = computeGpsDead(
            lastFixMs = lastFixMs,
            lastPacketMs = lastPacketMs,
            firstPacketMs = firstPacketMs,
            maxGapS = maxGap,
        )
        return Report(
            ownFixMaxGapS = maxGap,
            packetCount = packetCount,
            firstPacketMs = firstPacketMs,
            lastPacketMs = lastPacketMs,
            gpsDead = gpsDead,
            hotColdTimeMode = hotColdTimeMode,
            modes = modes,
        )
    }

    // ── v5 §2: parse(jsonl) — структурированный разбор лога ─────────────────

    /**
     * One parsed log line.
     *
     * Packet lines carry the RF/FSM fields; map-snapshot lines carry the
     * `own=`/`target=`/`streak=` triple. A line is exactly one of the two.
     */
    data class Event(
        val t: Long,
        /** true — map-snapshot record, false — beacon packet. */
        val snapshot: Boolean,
        /** Значение поля "event" ("arrow-trace", "link-lost", …); null — пакет. */
        val event: String? = null,
        // ── packet fields ──
        val nodeNum: Long? = null,
        val packetId: Long? = null,
        val rssi: Double? = null,
        val snr: Double? = null,
        val s: Double? = null,
        val hops: Int? = null,
        val heading: Double? = null,
        val omega: Double? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        val acc: Double? = null,
        val speed: Double? = null,
        val mode: String? = null,
        val bearing: Double? = null,
        val bearingSource: String? = null,
        val scanPhase: String? = null,
        val binsFilled: Int? = null,
        val gate: String? = null,
        val hotCold: String? = null,
        val reject: String? = null,
        val burst: String? = null,
        /** v5.6 WP-3: поле "regime" пакетной строки (BOOTSTRAP/ZONE_GUIDE/…). */
        val regime: String? = null,
        // ── map-snapshot fields ──
        val ownLat: Double? = null,
        val ownLon: Double? = null,
        val ownAgeS: Double? = null,
        val targetLat: Double? = null,
        val targetLon: Double? = null,
        val targetValid: Boolean? = null,
        val streak: Int? = null,
    ) {
        /** §9: usable direct packet = nodeNum && hops == 0 && reject == null. */
        val usable: Boolean
            get() = !eventRecord && nodeNum != null && hops == USABLE_HOPS && reject == null

        /** true — служебная запись не-пакет (event=…: map-snapshot/arrow-trace/…). */
        val eventRecord: Boolean
            get() = snapshot || event != null

        /** §9: walking segment membership is decided by speed. */
        val walking: Boolean
            get() = usable && (speed ?: 0.0) > WALKING_SPEED_MPS
    }

    /**
     * Parse the log into events, in file order.
     *
     * Tolerates the two shapes the field writer actually produces:
     *  - lines WITHOUT the enclosing `{}` (the field log has none — see
     *    [findKey], which accepts a key at offset 0);
     *  - a truncated final line (the writer was killed mid-record) — skipped.
     *
     * @param jsonl full file content.
     */
    fun parse(jsonl: String): List<Event> {
        val out = ArrayList<Event>(2048)
        for (rawLine in jsonl.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val t = readLong(line, "t") ?: continue
            val event = readString(line, "event")
            val parsed = if (event == "map-snapshot") {
                val snap = readString(line, "mapSnapshot")
                parseSnapshot(t, snap)
            } else {
                parsePacket(t, line)
            }
            // Любая запись с event != null (arrow-trace, link-lost, …) — не
            // пакет: поля bearing/bearingSource там ВЫВОД движка, а не вход.
            out += if (event != null) parsed.copy(event = event) else parsed
        }
        return out
    }

    private fun parsePacket(t: Long, line: String): Event = Event(
        t = t,
        snapshot = false,
        nodeNum = readLong(line, "nodeNum"),
        packetId = readLong(line, "packetId"),
        rssi = readDouble(line, "rssi"),
        snr = readDouble(line, "snr"),
        s = readDouble(line, "S"),
        hops = readLong(line, "hops")?.toInt(),
        heading = readDouble(line, "heading"),
        omega = readDouble(line, "omega"),
        lat = readDouble(line, "lat"),
        lon = readDouble(line, "lon"),
        acc = readDouble(line, "acc"),
        speed = readDouble(line, "speed"),
        mode = readString(line, "mode"),
        bearing = readDouble(line, "bearing"),
        bearingSource = readString(line, "bearingSource"),
        scanPhase = readString(line, "scanPhase"),
        binsFilled = readLong(line, "binsFilled")?.toInt(),
        gate = readString(line, "gate"),
        hotCold = readString(line, "hotCold"),
        reject = readString(line, "reject"),
        burst = readString(line, "burst"),
        regime = readString(line, "regime"),
    )

    /**
     * `plotApprox=…;own=47,48743,40,08010,age=26s;target=null,valid=false;streak=0;`
     *
     * Coordinates use a COMMA decimal separator (the field writer formats with
     * the device locale), so `47,48743` is one number, not two. [parseCoordTriple]
     * splits on the `=`/`,`/`;` boundaries instead of guessing.
     */
    private fun parseSnapshot(t: Long, snap: String?): Event {
        if (snap == null) return Event(t = t, snapshot = true)
        val own = snap.substringAfter("own=", "").substringBefore(';')
        val target = snap.substringAfter("target=", "").substringBefore(';')
        val ownParts = if (own.isEmpty() || own == "null") {
            null
        } else {
            parseCoordTriple(own)
        }
        val targetParts = if (target.isEmpty() || target == "null") {
            null
        } else {
            parseCoordTriple(target)
        }
        return Event(
            t = t,
            snapshot = true,
            ownLat = ownParts?.first,
            ownLon = ownParts?.second,
            ownAgeS = parseAge(own),
            targetLat = targetParts?.first,
            targetLon = targetParts?.second,
            targetValid = target.contains("valid=true"),
            streak = parseTrailingInt(snap, "streak="),
        )
    }

    /**
     * `…,age=26s` → 26.0. The snapshot is a `;`-separated key=value string with
     * NO quotes, so the JSON readers above cannot see it — parse it directly.
     */
    private fun parseAge(ownSegment: String): Double? {
        val at = ownSegment.indexOf(",age=")
        if (at < 0) return null
        var i = at + ",age=".length
        val start = i
        while (i < ownSegment.length && (ownSegment[i].isDigit() || ownSegment[i] == '.' ||
                ownSegment[i] == '-' || ownSegment[i] == '+'
            )
        ) {
            i++
        }
        if (i == start) return null
        return ownSegment.substring(start, i).toDoubleOrNull()
    }

    /** `…;streak=0;` → 0. Same reason as [parseAge]: no quotes in the snapshot. */
    private fun parseTrailingInt(snap: String, prefix: String): Int? {
        val at = snap.indexOf(prefix)
        if (at < 0) return null
        var i = at + prefix.length
        val start = i
        while (i < snap.length && (snap[i].isDigit() || snap[i] == '-')) i++
        if (i == start) return null
        return snap.substring(start, i).toIntOrNull()
    }

    /** `47,48743,40,08010` → (47.48743, 40.08010); null when the shape is wrong. */
    private fun parseCoordTriple(s: String): Pair<Double, Double>? {
        val parts = s.split(',').map { it.trim() }
        if (parts.size < 4) return null
        val lat = (parts[0] + "." + parts[1]).toDoubleOrNull() ?: return null
        val lon = (parts[2] + "." + parts[3]).toDoubleOrNull() ?: return null
        return lat to lon
    }

    // ── v5 §2: simulate(jsonl, zonedArbiter) — детерминированный прогон ─────

    /**
     * Re-run the session through a real [NavigatorEngine] and read the arrow at
     * every usable packet.
     *
     * Determinism: events are fed in `t` order and the engine clock is pinned to
     * `t` via [NavigatorEngine.debugTick], so the same file yields the same
     * report on any machine.
     *
     * @param jsonl full file content.
     * @param zonedArbiter true — v5 regime arbiter ([RegimeArbiter]); false —
     *   the legacy chain via [NavigatorEngine.debugArrowLegacy].
     */
    fun simulate(jsonl: String, zonedArbiter: Boolean): Report {
        val events = parse(jsonl)
        val base = replay(jsonl)
        val engine = NavigatorEngine()
        engine.selectedNode = events.firstNotNullOfOrNull { it.nodeNum }

        var regime = Regime.BOOTSTRAP
        var proxEnterStreak = 0
        var proxExitStreak = 0
        var nearRssiStreak = 0
        var lastSource: String? = null
        var lastBearing: Double? = null
        var lastOwnFix: OwnFix? = null

        /* v5 P1: якорь PROXIMITY-латча в сим-колонке — тот же смысл, что
           lastValidArrowMs в движке (§3): момент последнего СВЕЖЕГО азимута. */
        var lastValidBearing: Double? = null
        var lastValidMs: Long = 0L

        /* v5.1 (§3.6): анти-флик гейт сим-колонки — тот же [HotColdFlipGate],
           что и в движке. ПРОИЗВОДНЫЙ от лога (в логе состояния трекера нет —
           [NavigatorEngine.debugSnapshot] собирает hotColdState из своего
           трекера, который в реплее почти пуст): direction = состояние
           hotCold из ПОЛЯ лога, observe — на каждом usable-пакете (не на
           каждом тике: снапшоты в движке observe не двигают — parity). */
        val flipGate = HotColdFlipGate()

        var usableWalking = 0
        var arrowWalking = 0
        var nullCloseFound = 0
        var srcSwitches = 0
        var regimeSwitches = 0
        var jumps = 0
        var zoneEvents = 0
        var zoneWithin = 0

        /* §9: метрика «смен источника/мин строго внутри ZONE_GUIDE».
           Знаменатель — минуты, проведённые в ZONE_GUIDE; числитель — смены,
           у которых ОБА конца в ZONE_GUIDE. prevZone нужен, чтобы не засчитать
           сам вход в зону как дрожание источника. */
        var zoneSpanMs = 0L
        var zoneLastMs: Long? = null
        var zoneSourceSwitches = 0
        var prevZone = false
        var prevZoneSource: String? = null

        for (ev in events) {
            if (ev.snapshot) {
                // Map-snapshot: the log's own position record. Feed it as a fix so
                // the engine's geometry sees the same own-track the field build had.
                val oLat = ev.ownLat
                val oLon = ev.ownLon
                if (oLat != null && oLon != null) {
                    val fix = OwnFix(
                        lat = oLat,
                        lon = oLon,
                        accuracyM = 10.0f,
                        speedMps = 0.0f,
                        tsMs = ev.t,
                    )
                    lastOwnFix = fix
                    engine.onOwnFix(fix)
                }
                continue
            }

            // Packet: reconstruct the sample and the heading, then tick on the log clock.
            ev.heading?.let { engine.setHeading(it, wallClockMs = ev.t) }
            val node = ev.nodeNum
            if (node != null && ev.rssi != null) {
                engine.onSample(
                    MeshSample(
                        nodeNum = node,
                        // MeshSample.rssiDb is Int? (rx_rssi from MeshPacket), while the
                        // log stores the float S/rssi pair — round to the wire type.
                        rssiDb = ev.rssi?.toInt(),
                        snr = ev.snr,
                        hops = ev.hops ?: 0,
                        viaMqtt = false,
                        portNum = 0,
                        position = null,
                        rxTimeSec = ev.t / 1000L,
                        packetId = ev.packetId?.toInt() ?: 0,
                    ),
                    nowMs = ev.t,
                )
            }
            engine.debugTick(ev.t)

            if (!ev.usable) continue

            // ── regime counters (layer-owned, FSM untouched) ──
            val fastS = ev.s
            if (fastS != null && fastS >= NavigatorEngine.PROXIMITY_CLOSE_DBM) {
                proxEnterStreak++
            } else {
                proxEnterStreak = 0
            }
            if (fastS != null && fastS < NavigatorEngine.PROXIMITY_EXIT_DBM) {
                proxExitStreak++
            } else {
                proxExitStreak = 0
            }
            if (fastS != null && fastS >= NavigatorEngine.REGIME_NEAR_RSSI_ENTER) {
                nearRssiStreak++
            } else {
                nearRssiStreak = 0
            }

            val inputs = engine.debugSnapshot(ev.t)

            /* v5.1 (§3.6): анти-флик сим-колонки. Direction берём из ПОЛЯ
               лога (hotCold): в реплее собственный трекер движка почти пуст
               (одна клетка на точку старта), поэтому прод-трекер здесь
               не воспроизводим — поле лога есть честный источник направления.
               observe на каждом usable-пакете (движок двигает свою серию на
               тике — здесь пакет = тик), затем гейтнутый кандидат
               подменяет inputs.hotColdState (parity с debugSnapshot в проде). */
            val loggedHcState = when (ev.hotCold?.substringBefore(';')) {
                "APPROACH" -> HotColdTracker.State.APPROACH
                "RECEDE" -> HotColdTracker.State.RECEDE
                else -> HotColdTracker.State.FLAT
            }
            val hcGated = zonedArbiter &&
                inputs.hotColdState != null &&
                loggedHcState != HotColdTracker.State.FLAT &&
                /* observe только при СМЕНЕ ведущего направления: первое
                   появление фиксируется без задержки (parity: прод observe
                   идёт каждым тиком, но direction там физически стабилен
                   между пакетами), а гейт закрывается ТОЛЬКО на смене —
                   иначе hold-якорь продлевается сам собой через гейтнутые
                   null-тики и метрики расходятся с прод-поведением. */
                flipGate.lastLeadState != null &&
                flipGate.lastLeadState != loggedHcState &&
                !flipGate.observe(loggedHcState)
            val gatedInputs = if (hcGated) inputs.copy(hotColdState = null) else inputs
            regime = if (zonedArbiter) {
                RegimeArbiter.decideRegime(
                    inputs = inputs,
                    nowMs = ev.t,
                    currentRegime = regime,
                    proxEnterStreak = proxEnterStreak,
                    proxExitStreak = proxExitStreak,
                    nearRssiStreak = nearRssiStreak,
                )
            } else {
                Regime.BOOTSTRAP
            }

            /* v5 P1: sim-v3 — ЧИСТЫЙ decideArrow поверх decideRegime.
               Раньше здесь стояла заглушка «echo inputs.bearing», то есть
               колонка v3 измеряла не арбитраж, а то же самое, что legacy.
               Теперь источник выбирает regime-слой; движок по-прежнему
               поставляет кандидатов (debugSnapshot). */
            val decision = if (zonedArbiter) {
                val chosen = RegimeArbiter.decideArrow(gatedInputs, regime, ev.t)
                /* PROXIMITY: стрелка не гаснет никогда (§3) — если decider не
                   нашёл источника, держим последний валидный азимут в пределах
                   PROXIMITY_LATCH_TTL_MS. Тот же бюджет, что в движке. */
                /* §3: бюджет удержания PER-REGIME, а не только для PROXIMITY.
                   BOOT/NEAR/ZONE — REGIME_HOLD_TTL_MS (20 с), PROXIMITY —
                   PROXIMITY_LATCH_TTL_MS (300 с). Якорь один: lastValidMs —
                   момент последнего СВЕЖЕГО азимута, поэтому hold не стекается. */
                val budgetMs = if (regime == Regime.PROXIMITY) {
                    NavigatorEngine.PROXIMITY_LATCH_TTL_MS
                } else {
                    NavigatorEngine.REGIME_HOLD_TTL_MS
                }
                val bearing = when {
                    chosen.bearing != null -> chosen.bearing
                    lastValidBearing != null && ev.t - lastValidMs <= budgetMs ->
                        lastValidBearing
                    else -> null
                }
                if (bearing != null) {
                    lastValidBearing = bearing
                    lastValidMs = ev.t
                }
                chosen.copy(bearing = bearing)
            } else {
                engine.debugArrowLegacy(ev.t)
            }

            // ── §9 metrics ──
            if (ev.walking) {
                usableWalking++
                if (decision.bearing != null) arrowWalking++
                if (lastSource != null && decision.source != lastSource) srcSwitches++
                if (lastBearing != null && decision.bearing != null) {
                    if (Geo.angularDistance(lastBearing, decision.bearing) > BEARING_JUMP_DEG) jumps++
                }
            }
            if (ev.mode == "CLOSE" || ev.mode == "FOUND") {
                if (decision.bearing == null) nullCloseFound++
            }
            if (regime == Regime.ZONE_GUIDE) {
                zoneEvents++
                val zoneCentre = zoneCentreBearing(inputs)
                if (zoneCentre != null && decision.bearing != null &&
                    Geo.angularDistance(decision.bearing, zoneCentre) <= ZONE_DEV_THRESHOLD_DEG
                ) {
                    zoneWithin++
                }
            }
            if (lastSource != null && decision.source != lastSource) regimeSwitches++

            /* §9: ZONE-only смена источника. Считаем только переходы, целиком
               лежащие в ZONE_GUIDE: вход в зону (prevZone == false) — это не
               дрожание внутри зоны, а смена режима. */
            val inZone = regime == Regime.ZONE_GUIDE
            if (inZone) {
                if (zoneLastMs == null) {
                    zoneLastMs = ev.t
                } else {
                    zoneSpanMs += (ev.t - zoneLastMs).coerceAtLeast(0L)
                }
                zoneLastMs = ev.t
                if (prevZone && prevZoneSource != null && decision.source != prevZoneSource) {
                    zoneSourceSwitches++
                }
                prevZoneSource = decision.source
            }
            prevZone = inZone

            lastSource = decision.source
            lastBearing = decision.bearing
        }

        /* Хвостовая секция: ZONE_GUIDE мог закончиться не на последнем пакете —
           интервал от последнего zone-события до конца сеанса в зону не входит. */
        val zoneMin = if (zoneSpanMs > 0) zoneSpanMs / 60_000.0 else null

        val spanMin = if (base.firstPacketMs != null && base.lastPacketMs != null) {
            ((base.lastPacketMs - base.firstPacketMs) / 60_000.0)
        } else {
            null
        }
        return base.copy(
            column = if (zonedArbiter) "sim-v3" else "sim-legacy",
            usableWalking = usableWalking,
            arrowShareWalking = if (usableWalking > 0) arrowWalking.toDouble() / usableWalking else null,
            nullArrowCloseFound = nullCloseFound,
            sourceSwitchesPerMin = if (spanMin != null && spanMin > 0) srcSwitches / spanMin else null,
            zoneSwitchesPerMin = if (spanMin != null && spanMin > 0) regimeSwitches / spanMin else null,
            zoneSourceSwitchesPerMin =
                if (zoneMin != null && zoneMin > 0) zoneSourceSwitches / zoneMin else null,
            zoneMinutes = zoneMin,
            zoneSourceSwitches = zoneSourceSwitches,
            bearingJumps120 = jumps,
            zoneDeviationOver30Share =
                if (zoneEvents > 0) zoneWithin.toDouble() / zoneEvents else null,
            assumptions = ASSUMPTIONS,
        )
    }

    /** §9: reconstruction assumptions — printed into the report, never hidden. */
    val ASSUMPTIONS: List<String> = listOf(
        "rays (RayFix) are absent in BOTH sim columns — the log does not record them",
        "the gradient is absent in BOTH sim columns — it is derived from the odometer, " +
            "which the reconstruction cannot reproduce exactly",
        "spatialFix is reconstructed deterministically from the log's own=/target= " +
            "snapshot fields, not by re-running SpatialLocator",
        "the engine clock is pinned to the log's t (NavigatorEngine.debugTick), so the " +
            "run is reproducible on any machine",
    )

    /** Bearing from own to the reconstructed zone centre, or null when unknown. */
    private fun zoneCentreBearing(inputs: ArrowInputs): Double? {
        val f = inputs.spatialFix ?: return null
        val o = inputs.ownPair ?: return null
        return Geo.bearing(o.first, o.second, f.lat, f.lon)
    }

    /**
     * §9: one row of the three-column table (field-log / sim-legacy / sim-v3).
     *
     * Kept public because the §2 contract names it; [acceptanceTable] is what
     * actually renders a report, since a table with a header on every row is not
     * a table.
     *
     * @param field human-readable metric name.
     * @param legacy value from the sim-legacy column.
     * @param v3 value from the sim-v3 column.
     */
    fun reportTable(field: String, legacy: String, v3: String): String =
        "| " + field + " | " + legacy + " | " + v3 + " |\n"

    /** §9: the three-column overload (field-log / sim-legacy / sim-v3). */
    fun reportTable(field: String, fieldLog: String, legacy: String, v3: String): String =
        "| " + field + " | " + fieldLog + " | " + legacy + " | " + v3 + " |\n"

    /** §9: the table header, emitted once per report. */
    private const val TABLE_HEADER =
        "| metric | field-log | sim-legacy | sim-v3 |\n|---|---|---|---|\n"

    /**
     * §9: the field-log column — what the device ACTUALLY published, read straight
     * out of the log's own `bearing`/`bearingSource` fields.
     *
     * This is a reference, not a comparison: the device ran the legacy chain, so
     * the column shows the pre-v5 defect (null arrows in CLOSE/FOUND, source
     * oscillation) that the two sim columns are measured against.
     */
    fun fieldColumn(jsonl: String): Report {
        val events = parse(jsonl)
        val base = replay(jsonl)
        val usable = events.filter { it.usable }
        val walking = usable.filter { it.walking }

        var arrowWalking = 0
        var nullCloseFound = 0
        var srcSwitches = 0
        var jumps = 0
        var lastSrc: String? = null
        var lastBearing: Double? = null
        /* §9: null-стрелка считается по ВСЕМ usable-пакетам CLOSE/FOUND, а доля
           стрелки — только по walking-сегменту. Числитель и знаменатель доли
           обязаны быть из одного множества, иначе 193/281 вместо 184/281. */
        for (ev in usable) {
            if (ev.mode == "CLOSE" || ev.mode == "FOUND") {
                if (ev.bearing == null) nullCloseFound++
            }
        }
        for (ev in walking) {
            if (ev.bearing != null) arrowWalking++
        }
        for (ev in walking) {
            if (ev.bearingSource != null) {
                if (lastSrc != null && ev.bearingSource != lastSrc) srcSwitches++
                lastSrc = ev.bearingSource
            }
            if (ev.bearing != null) {
                if (lastBearing != null &&
                    Geo.angularDistance(lastBearing, ev.bearing) > BEARING_JUMP_DEG
                ) {
                    jumps++
                }
                lastBearing = ev.bearing
            }
        }
        val spanMin = packetSpanMin(events)
        return base.copy(
            column = "field-log",
            usableWalking = walking.size,
            arrowShareWalking = if (walking.isNotEmpty()) arrowWalking.toDouble() / walking.size else null,
            nullArrowCloseFound = nullCloseFound,
            sourceSwitchesPerMin = if (spanMin != null && spanMin > 0) srcSwitches / spanMin else null,
            bearingJumps120 = jumps,
        )
    }

    /** Minutes between the FIRST and LAST packet line (snapshots excluded). */
    private fun packetSpanMin(events: List<Event>): Double? {
        val first = events.firstOrNull { !it.snapshot }?.t ?: return null
        val last = events.lastOrNull { !it.snapshot }?.t ?: return null
        return (last - first) / 60_000.0
    }

    /**
     * §9: full acceptance table for one session, all three columns.
     *
     * The field-log column is a REFERENCE (it is what the device actually did);
     * the two sim columns are the comparison that decides acceptance.
     */
    fun acceptanceTable(jsonl: String): String {
        val field = fieldColumn(jsonl)
        val legacy = simulate(jsonl, zonedArbiter = false)
        val v3 = simulate(jsonl, zonedArbiter = true)
        return buildString {
            append("### Replay acceptance\n\n")
            append(TABLE_HEADER)
            append(reportTable("usable walking packets", field.usableWalking.toString(), legacy.usableWalking.toString(), v3.usableWalking.toString()))
            append(reportTable("arrow share (walking)", pct(field.arrowShareWalking), pct(legacy.arrowShareWalking), pct(v3.arrowShareWalking)))
            append(reportTable("null arrow CLOSE/FOUND", field.nullArrowCloseFound.toString(), legacy.nullArrowCloseFound.toString(), v3.nullArrowCloseFound.toString()))
            append(reportTable("source switches/min", num(field.sourceSwitchesPerMin), num(legacy.sourceSwitchesPerMin), num(v3.sourceSwitchesPerMin)))
            append(reportTable("regime switches/min", "n/a", num(legacy.zoneSwitchesPerMin), num(v3.zoneSwitchesPerMin)))
            append(reportTable("ZONE-only source switches/min (≤2.0)", "n/a", num(legacy.zoneSourceSwitchesPerMin), num(v3.zoneSourceSwitchesPerMin)))
            append(reportTable("ZONE minutes", "n/a", num(legacy.zoneMinutes), num(v3.zoneMinutes)))
            append(reportTable("bearing jumps >120°", field.bearingJumps120.toString(), legacy.bearingJumps120.toString(), v3.bearingJumps120.toString()))
            append(reportTable("ZONE ≤30° share", "n/a", pct(legacy.zoneDeviationOver30Share), pct(v3.zoneDeviationOver30Share)))
            append("\nAssumptions:\n")
            for (a in v3.assumptions) append("- ").append(a).append('\n')
        }
    }

    private fun pct(v: Double?): String =
        if (v == null) "n/a" else String.format(java.util.Locale.ROOT, "%.1f%%", v * 100.0)

    private fun num(v: Double?): String =
        if (v == null) "n/a" else String.format(java.util.Locale.ROOT, "%.2f", v)

    /**
     * v5.3 Section 10: GPS_DEAD = packets were arriving (the radio was alive)
     * but the longest own-fix gap exceeded [GPS_DEAD_GAP_S].
     *
     * A session that never had a fix at all is also dead, provided it lasted
     * longer than the threshold — that is the "subscription never came up" case.
     */
    private fun computeGpsDead(
        lastFixMs: Long?,
        lastPacketMs: Long?,
        firstPacketMs: Long?,
        maxGapS: Long?,
    ): Boolean {
        val packetsAlive = lastPacketMs != null && firstPacketMs != null &&
            lastPacketMs > firstPacketMs
        if (maxGapS != null && maxGapS > GPS_DEAD_GAP_S) return true
        if (lastFixMs == null && packetsAlive) {
            val lp = lastPacketMs ?: return false
            val fp = firstPacketMs ?: return false
            return (lp - fp) / 1000L > GPS_DEAD_GAP_S
        }
        return false
    }

    private fun gapS(prev: Long?, now: Long): Long =
        if (prev == null) 0L else ((now - prev) / 1000L).coerceAtLeast(0L)

    // ── Minimal JSON field readers ──────────────────────────────────────────
    // Hand-rolled on purpose: org.json is stubbed on the JVM unit-test classpath
    // (see SessionLog KDoc), so the same limitation applies here.

    private fun readLong(json: String, key: String): Long? =
        readNumber(json, key)?.toLong()

    private fun readDouble(json: String, key: String): Double? = readNumber(json, key)

    private fun readNumber(json: String, key: String): Double? {
        val idx = findKey(json, key) ?: return null
        var i = idx
        while (i < json.length && (json[i] == ' ' || json[i] == ':')) i++
        val start = i
        if (i >= json.length) return null
        if (json[i] == '-' || json[i] == '+') i++
        var digits = 0
        while (i < json.length && (json[i].isDigit() || json[i] == '.' ||
                json[i] == 'e' || json[i] == 'E' || json[i] == '-' || json[i] == '+')
        ) {
            if (json[i].isDigit()) digits++
            i++
        }
        if (digits == 0) return null
        return json.substring(start, i).toDoubleOrNull()
    }

    private fun readString(json: String, key: String): String? {
        val idx = findKey(json, key) ?: return null
        var i = idx
        while (i < json.length && (json[i] == ' ' || json[i] == ':')) i++
        if (i >= json.length || json[i] != '"') return null
        i++
        val sb = StringBuilder()
        while (i < json.length && json[i] != '"') {
            if (json[i] == '\\' && i + 1 < json.length) {
                when (json[i + 1]) {
                    'n' -> sb.append('\n')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    else -> sb.append(json[i + 1])
                }
                i += 2
            } else {
                sb.append(json[i])
                i++
            }
        }
        return sb.toString()
    }

    /**
     * Index just past `"key":`, matching the key as a whole token so that
     * reading "lat" never matches inside "plat" and "mode" never matches inside
     * "scanMode".
     *
     * v5: the field writer emits lines WITHOUT the enclosing `{}` (verified on
     * session-20261227-123436.jsonl: the first byte is `"`), so a key at offset 0
     * is legal. The old guard required `{`/`,`/` ` before the key and therefore
     * matched nothing on a brace-less line — [replay] silently returned
     * packetCount = 0 for the whole field log.
     */
    private fun findKey(json: String, key: String): Int? {
        val needle = "\"$key\""
        var from = 0
        while (true) {
            val at = json.indexOf(needle, from)
            if (at < 0) return null
            val before = if (at == 0) '"' else json[at - 1]
            val after = at + needle.length
            val afterCh = if (after < json.length) json[after] else ' '
            val keyEnds = afterCh == ':' || afterCh == ' ' || afterCh == ',' || afterCh == '}'
            val keyStarts = before == '{' || before == ',' || before == ' ' || before == '"'
            if (keyEnds && keyStarts) return after + 1
            from = at + 1
        }
    }

    // ── v5.2: full-engine tick replay ───────────────────────────────────────

    /**
     * v5.2 test-only: full-engine tick replay of a field log.
     *
     * Unlike [simulate] (which reads the arrow only at usable packets), this
     * harness drives the real [NavigatorEngine] at a 1 s cadence between log
     * events. It is the counterfactual engine needed to prove that the v5.2
     * single-writer regime eliminates the legacy writer's bearing teleports.
     *
     * Event ordering is exactly as specified:
     *  - map-snapshot lines feed [NavigatorEngine.onOwnFix] with the log's own
     *    lat/lon, accuracyM = 10f, tsMs = t — but ONLY when the snapshot's own
     *    fix is fresh (age ≤ 45 s, same budget as [NavigatorEngine.ownFresh]):
     *    a stale snapshot is rejected by the engine itself, so feeding it only
     *    burns ticks;
     *  - packet lines feed [NavigatorEngine.setHeading] then [NavigatorEngine.onSample];
     *  - every packet is followed by one [NavigatorEngine.debugTick];
     *  - between events the tick cadence is ADAPTIVE: gap ≤ 30 s → 1 s ticks,
     *    gap > 30 s → a single tick of the whole gap (a trip/parking tail is
     *    never materialised second by second).
     *
     * The [HotColdTracker.feed] invariant is preserved: only [onSample] feeds
     * the tracker, so gap ticks do not double-feed it.
     *
     * The sim window is bounded by the beacon's own clusters
     * ([packetClusters]): each inter-packet gap > [CLUSTER_GAP_MS] splits the
     * log into clusters (вечерний/парковочный). [simulateEngine] runs ONE
     * cluster window [clusterStartMs, clusterEndMs +
     * [ACTIVE_WINDOW_TAIL_MS]]; packet-less tails are not replayed at all —
     * a multi-hour field log finishes in seconds of wall time.
     * [simulateEngineClusters] maps every cluster.
     *
     * Metrics are computed over the cluster's ACTIVE window: the first to the
     * last beacon packet of the cluster. [slewViolations] is the v5.2.1
     * sampling-independent metric (see [EngineReport]).
     */
    fun simulateEngine(
        jsonl: String,
        flags: SimFlags,
        clusterStartMs: Long = Long.MIN_VALUE,
        clusterEndMs: Long = Long.MAX_VALUE,
    ): EngineReport {
        val events = parse(jsonl)
        val engine = NavigatorEngine()
        engine.zonedArbiterOverride = flags.singleWriter
        engine.selectedNode = events.firstNotNullOfOrNull { it.nodeNum }

        /* v5.3: окно реплея ограничено пакетам маяка: хвост после последнего
           пакета (поездка/стоянка без пакетов) не прогоняется вовсе. */
        val firstPacket = events.firstOrNull { !it.eventRecord }
        val lastPacket = events.lastOrNull { !it.eventRecord }
        if (firstPacket == null || lastPacket == null) {
            return EngineReport(
                flags = flags,
                slewViolations = 0,
                flipFlops = 0,
                nullOscillation = 0,
                arrowShare = null,
                activeWindowMs = 0L,
                ticks = 0,
            )
        }
        val clusterLo = maxOf(firstPacket.t, clusterStartMs)
        val clusterHi = minOf(lastPacket.t, clusterEndMs)
        if (clusterLo > clusterHi) {
            return EngineReport(
                flags = flags,
                slewViolations = 0,
                flipFlops = 0,
                nullOscillation = 0,
                arrowShare = null,
                activeWindowMs = 0L,
                ticks = 0,
            )
        }
        val clusterPackets = events.filter {
            !it.eventRecord && it.t >= clusterLo && it.t <= clusterHi
        }
        if (clusterPackets.isEmpty()) {
            return EngineReport(
                flags = flags,
                slewViolations = 0,
                flipFlops = 0,
                nullOscillation = 0,
                arrowShare = null,
                activeWindowMs = 0L,
                ticks = 0,
            )
        }
        val firstPacketMs = clusterPackets.first().t
        val lastPacketMs = clusterPackets.last().t
        val windowEndMs = clusterHi + ACTIVE_WINDOW_TAIL_MS
        val simEvents = events.filter { it.t >= clusterLo && it.t <= windowEndMs }

        var lastEventMs: Long? = null
        var lastSnapshotOwn: Triple<Double, Double, Long>? = null
        var lastBeacon: Pair<Double, Double>? = null
        for (candidate in simEvents) {
            if (candidate.snapshot && candidate.targetLat != null && candidate.targetLon != null) {
                lastBeacon = candidate.targetLat to candidate.targetLon
                break
            }
        }
        var ticks = 0
        /* v5.3 perf-диагностика: сколько раз реально прошёл рейт-лимит
           (SPATIAL_FIX_INTERVAL_MS) — сверяется с часами симуляции. */
        var spatialRecomputes = 0
        var lastSpatialTickMs = -1L

        /* v5.2.1 метрика: sampling-independent. Последовательные тики с
           non-null bearing: violation только при 0 < dt ≤ SLEW_MAX_DT_MS и
           rate > лимит (90°/с — лишь при dist > 120°). Гэп > 5 с (в т.ч.
           коллапснутый) — НЕ violation; >120° через коллапснутый гэп —
           отдельный диагностический счётчик teleportsAcrossGap. */
        var slewViolations = 0
        var teleportsAcrossGap = 0
        var flipFlops = 0
        var nullOscillation = 0
        var arrowTicks = 0
        var activeTicks = 0

        /* v5.6 WP-3: счётчик инварианта zoneGuideDrops — переход ZONE_GUIDE →
           BOOTSTRAP при активной информативной зоне (см. EngineReport). */
        var zoneGuideDrops = 0
        var prevRegimeForDrop = engine.currentRegime
        val regimeTicks = HashMap<Regime, Int>()
        val regimeBearingTicks = HashMap<Regime, Int>()
        val regimeSources = HashMap<Regime, HashMap<String, Int>>()
        var zoneGuideNullBearingTicks = 0
        var zoneSpanMs = 0L
        var zoneLastMs: Long? = null
        var zoneGuideFarTicks = 0
        var zoneGuideMinDistM = Double.POSITIVE_INFINITY
        var zoneGuideMaxDistM = Double.NEGATIVE_INFINITY
        val tickBearingSeries = ArrayList<TickBearingPoint>(2048)
        val spatialFixByPacket = HashMap<Int, com.example.loranav.core.SpatialLocator.Fix?>()
        val packetDiagnostics = ArrayList<PacketDiagnostic>()
        var packetIndex = -1
        var lastTickMs: Long? = null

        var lastBearing: Double? = null
        var lastBearingMs: Long? = null
        /* v5.2.1 §4: серия вывода стрелки для отчёта (только в активном
           окне, только non-null). */
        val packetBearingSeries = ArrayList<BearingPoint>(2048)

        // flip-flop state machine
        var lastTurnMs: Long? = null
        var lastTurnDir: Int = 0

        // null-oscillation state
        var lastNonNullMs: Long? = null

        fun tick(nowMs: Long) {
            if (nowMs <= 0L || (lastTickMs != null && nowMs <= lastTickMs!!)) return
            lastTickMs = nowMs
            engine.debugTick(nowMs)
            ticks++
            /* v5.6 WP-3: фиксируем переход ZONE_GUIDE → BOOTSTRAP только при
               активной информативной зоне: spatialFix информативен и own свеж.
               Без этих условий штатный выход зоны по геометрии (own протух)
               считался бы «дропом» и инвариант был бы недостижим. */
            val regimeNow = engine.currentRegime
            if (prevRegimeForDrop == Regime.ZONE_GUIDE && regimeNow == Regime.BOOTSTRAP) {
                val snap = engine.debugSnapshot(nowMs)
                if (snap.zoneInformative && snap.ownFresh) zoneGuideDrops++
            }
            prevRegimeForDrop = regimeNow
            val b = engine.state().bearingDeg
            val inActive = nowMs >= firstPacketMs && nowMs <= lastPacketMs
            tickBearingSeries += TickBearingPoint(nowMs, b, engine.bearingSourceDebug)
            if (inActive) {
                regimeTicks[regimeNow] = (regimeTicks[regimeNow] ?: 0) + 1
                val source = engine.bearingSourceDebug ?: "none"
                val sources = regimeSources.getOrPut(regimeNow) { HashMap<String, Int>() }
                sources[source] = (sources[source] ?: 0) + 1
                if (b != null) {
                    regimeBearingTicks[regimeNow] =
                        (regimeBearingTicks[regimeNow] ?: 0) + 1
                } else if (regimeNow == Regime.ZONE_GUIDE) {
                    zoneGuideNullBearingTicks++
                }
                if (regimeNow == Regime.ZONE_GUIDE) {
                    val inputs = engine.debugSnapshot(nowMs)
                    val dist = inputs.zoneDistM
                    val sigma = inputs.spatialFix?.sigmaM ?: 0.0
                    if (dist != null && dist >= 10.0 &&
        dist < kotlin.math.max(2.0 * sigma, NavigatorEngine.REGIME_FAR_ENTER_MIN_M)
    ) {
        zoneGuideFarTicks++
        zoneGuideMinDistM = if (dist < zoneGuideMinDistM) dist else zoneGuideMinDistM
        zoneGuideMaxDistM = if (dist > zoneGuideMaxDistM) dist else zoneGuideMaxDistM
    }
                    val lastZone = zoneLastMs
                    zoneSpanMs += if (lastZone == null) 1_000L else
                (nowMs - lastZone).coerceAtLeast(1_000L)
                    zoneLastMs = nowMs
                } else {
                    zoneLastMs = null
                }
            }
            val prevSpatial = lastSpatialTickMs
            if (prevSpatial < 0L ||
                nowMs - prevSpatial >= NavigatorEngine.SPATIAL_FIX_INTERVAL_MS
            ) {
                lastSpatialTickMs = nowMs
                spatialRecomputes++
            }
            if (inActive) {
                activeTicks++
                if (b != null) {
                    arrowTicks++
                    if (lastBearing != null) {
                        val dtMs = (nowMs - (lastBearingMs ?: nowMs)).coerceAtLeast(0L)
                        val delta = abs(Geo.angularDistance(lastBearing!!, b))
                        val slewDps = if (delta > 120.0) 90.0 else NavigatorEngine.BEARING_MAX_SLEW_DPS
                        if (dtMs in 1L..SLEW_MAX_DT_MS) {
                            val rate = delta * 1000.0 / dtMs
                            if (rate > slewDps) slewViolations++
                        } else if (dtMs > SLEW_MAX_DT_MS && delta > 120.0) {
                            teleportsAcrossGap++
                        }
                        // flip-flop: >120° turn, back within 30 s
                        val dir = if (b > lastBearing!!) 1 else -1
                        if (delta > 120.0) {
                            if (lastTurnMs != null && nowMs - lastTurnMs!! < 30_000L &&
                                lastTurnDir != 0 && dir != lastTurnDir
                            ) {
                                flipFlops++
                            }
                            lastTurnMs = nowMs
                            lastTurnDir = dir
                        }
                    }
                    lastNonNullMs = nowMs
                } else {
                    if (lastNonNullMs != null && nowMs - lastNonNullMs < 5_000L) {
                        nullOscillation++
                    }
                }
                lastBearing = b
                lastBearingMs = nowMs
            }
        }

        fun advanceTo(targetMs: Long) {
            val from = lastEventMs ?: return
            val gap = targetMs - from
            if (gap <= 0L) return
            if (gap > ADAPTIVE_GAP_MS) {
                tick(targetMs)
            } else {
                var t = from + 1_000L
                while (t < targetMs) {
                    tick(t)
                    t += 1_000L
                }
            }
            lastEventMs = targetMs
        }

        val eventCount = simEvents.size
        val packetCount = simEvents.count { !it.eventRecord }
        val snapshotCount = simEvents.count { it.snapshot }
        var firstInformativeRatio: Double? = null
        for ((index, ev) in simEvents.withIndex()) {
            val sameTimestampAsPrevious = index > 0 && simEvents[index - 1].t == ev.t
            if (!sameTimestampAsPrevious) {
                if (lastEventMs == null) {
                    lastEventMs = ev.t
                } else {
                    advanceTo(ev.t)
                }
            }
            /* v5.3: стрелки/arrow-trace-строки (bearing/bearingSource в полях
               записи) — ВЫВОД движка, не вход: как состояние не кормим и
               тик не материализуем; только сдвигаем часовой якорь. */
            if (ev.snapshot) {
                engine.setDebugNowMs(ev.t)
                val targetLat = ev.targetLat
                val targetLon = ev.targetLon
                if (targetLat != null && targetLon != null) {
                    lastBeacon = targetLat to targetLon
                }
                /* v5.3: протухший own (age > 45 с) в onOwnFix НЕ подаётся —
                   движок отбросил бы его ownFresh-гейтом; тики не тратим.
                   age == null (в срезе нет поля) — подаём как прежде. */
                val age = ev.ownAgeS
                val freshEnough = age == null || age * 1000.0 <= OWN_SNAPSHOT_MAX_AGE_MS.toDouble()
                val oLat = ev.ownLat
                val oLon = ev.ownLon
                if (freshEnough && oLat != null && oLon != null) {
                    val previous = lastSnapshotOwn
                    val speed = previous?.let { (lat, lon, t) ->
        val dt = ((ev.t - t) / 1000.0).coerceAtLeast(0.0)
        if (dt > 0.0) {
            (Geo.distance(lat, lon, oLat, oLon) / dt).coerceIn(0.0, 3.0)
        } else 0.0
    } ?: 0.0
                    val course = previous?.let { (lat, lon, _) ->
        if (speed >= 0.5 && Geo.distance(lat, lon, oLat, oLon) >= 5.0) {
            Geo.bearing(lat, lon, oLat, oLon)
        } else null
    }
                    engine.onOwnFix(
        OwnFix(
            lat = oLat,
            lon = oLon,
            accuracyM = 10.0f,
            speedMps = speed.toFloat(),
            tsMs = ev.t,
            courseDeg = course?.toFloat(),
        ),
    )
                    lastSnapshotOwn = Triple(oLat, oLon, ev.t)
                }
                if (!sameTimestampAsPrevious) tick(ev.t)
            } else {
                engine.setDebugNowMs(ev.t)
                packetIndex++
                ev.heading?.let { engine.setHeading(it, wallClockMs = ev.t, accuracy = 3) }
                val node = ev.nodeNum
                if (node != null && ev.rssi != null) {
                    engine.onSample(
                        MeshSample(
                            nodeNum = node,
                            rssiDb = ev.rssi.toInt(),
                            snr = ev.snr,
                            hops = ev.hops ?: 0,
                            viaMqtt = false,
                            portNum = 0,
                            position = null,
                            rxTimeSec = ev.t / 1000L,
                            packetId = ev.packetId?.toInt() ?: 0,
                        ),
                        nowMs = ev.t,
                    )
                }
                if (!sameTimestampAsPrevious) tick(ev.t)
                val packetBearing = engine.state().bearingDeg
                if (packetBearing != null) {
                    packetBearingSeries += BearingPoint(ev.t, packetBearing, engine.bearingSourceDebug)
                }
                val inputs = engine.debugSnapshot(ev.t)
                val fix = inputs.spatialFix
                val zoneOk = inputs.zoneInformative &&
                    (fix?.sigmaM ?: Double.MAX_VALUE) <= NavigatorEngine.SPATIAL_REGION_SIGMA_M
                val ownLat = ev.lat ?: inputs.ownLat
                val ownLon = ev.lon ?: inputs.ownLon
                val beaconLat = ev.targetLat ?: lastBeacon?.first
                val beaconLon = ev.targetLon ?: lastBeacon?.second
                val distM = if (ownLat != null && ownLon != null &&
                    beaconLat != null && beaconLon != null
                ) {
                    Geo.distance(ownLat, ownLon, beaconLat, beaconLon)
                } else null
                packetDiagnostics += PacketDiagnostic(
                    index = packetIndex,
                    t = ev.t,
                    distM = distM,
                    sigmaM = fix?.sigmaM,
                    informative = fix?.informative == true,
                    bimodal = fix?.bimodal == true,
                    zoneOk = zoneOk,
                    ownFresh = inputs.ownFresh,
                    fastS = inputs.fastS,
                    regime = engine.currentRegime,
                    decisionSource = engine.bearingSourceDebug,
                )
                spatialFixByPacket[packetIndex] = fix
                if (firstInformativeRatio == null && fix?.informative == true && distM != null) {
                    firstInformativeRatio = 2.0 * fix.sigmaM / distM
                }
            }
        }

        val activeWindowMs = lastPacketMs - firstPacketMs

        return EngineReport(
            flags = flags,
            slewViolations = slewViolations,
            flipFlops = flipFlops,
            nullOscillation = nullOscillation,
            arrowShare = if (activeTicks > 0) arrowTicks.toDouble() / activeTicks else null,
            activeWindowMs = activeWindowMs,
            ticks = ticks,
            spatialRecomputes = spatialRecomputes,
            teleportsAcrossGap = teleportsAcrossGap,
            clusterStartMs = firstPacketMs,
            clusterEndMs = lastPacketMs,
            bearingSeries = tickBearingSeries.map { BearingPoint(it.t, it.bearing, it.source) },
            packetBearingSeries = packetBearingSeries,
            tickBearingSeries = tickBearingSeries,
            zoneGuideDrops = zoneGuideDrops,
            regimeTicks = regimeTicks,
            regimeBearingTicks = regimeBearingTicks,
            regimeDecisionSources = regimeSources.mapValues { (_, sources) ->
                sources.map { it.key to it.value }.sortedByDescending { it.second }.take(3)
            },
            zoneGuideNullBearingTicks = zoneGuideNullBearingTicks,
            bearingSeriesSize = tickBearingSeries.size,
            activeTickCount = activeTicks,
            zoneMinutes = zoneSpanMs / 60_000.0,
            spatialFixByPacket = spatialFixByPacket,
            eventCount = eventCount,
            packetCount = packetCount,
            snapshotCount = snapshotCount,
            calibrationSigmaR = engine.calibration.sigmaR,
            calibrationN = engine.calibration.n,
            fittedN = spatialFixByPacket.values.firstOrNull { it?.informative == true }?.n,
            firstInformativeRatio = firstInformativeRatio,
            packetDiagnostics = packetDiagnostics,
            zoneGuideFarTicks = zoneGuideFarTicks,
            zoneGuideMinDistM = if (zoneGuideFarTicks > 0) zoneGuideMinDistM else null,
            zoneGuideMaxDistM = if (zoneGuideFarTicks > 0) zoneGuideMaxDistM else null,
        )
    }

    /**
     * v5.3: хвост окна реплея после последнего пакета маяка (мс): движку
     * нужно время, чтобы дожить hold/TTL-состояния, но бесконечные хвосты
     * поездки/стоянки не материализуются.
     */
    const val ACTIVE_WINDOW_TAIL_MS = 300_000L

    /**
     * v5.3: порог адаптивного тика: gap между событиями больше этого значения
     * — один тик на величину gap (не 1-секундная сетка).
     */
    const val ADAPTIVE_GAP_MS = 30_000L

    /**
     * v5.3: бюджет свежести own-среза map-snapshot, мс — тот же, что
     * [NavigatorEngine.OWN_FIX_MAX_AGE_MS]; протухший срез в движок не путём.
     */
    const val OWN_SNAPSHOT_MAX_AGE_MS = 45_000L

    /**
     * v5.3 §1: межпакетный гэп больше этого значения разрывает лог на
     * кластеры активности маяка (вечерний/парковочный): 30 минут.
     */
    const val CLUSTER_GAP_MS = 1_800_000L

    /**
     * v5.3 metric v5.2.1: slew-метрика sampling-independent — между
     * последовательными тиками с non-null bearing учитываются только переходы
     * 0 < dt ≤ 5 с. Гэп > 5 с (в т.ч. коллапснутый адаптивным тиком) — не slew.
     */
    const val SLEW_MAX_DT_MS = 5_000L

    /**
     * v5.3 §4: симуляция ВСЕГО лога — список per-cluster отчётов
     * ([packetClusters] × [simulateEngine]). Один отчёт = один кластер.
     */
    fun simulateEngineClusters(jsonl: String, flags: SimFlags): List<EngineReport> =
        packetClusters(jsonl).map { simulateEngine(jsonl, flags, it[0], it[1]) }
}