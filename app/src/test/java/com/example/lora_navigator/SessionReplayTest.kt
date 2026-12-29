package com.example.lora_navigator

import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.Regime
import com.example.loranav.core.RegimeArbiter
import com.example.loranav.core.SessionReplay
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5.3 Section 10: replay-harness tests.
 *
 * The harness exists because session-20261226-190542 failed in the field with
 * `own_fix_max_gap_s = 3623` and nothing in the log said the GPS was dead.
 * These tests pin the metric definition and the GPS_DEAD flag.
 */
class SessionReplayTest {

    /** One packet line; [lat]/[lon] present means the engine had an own fix. */
    private fun packetLine(
        tMs: Long,
        withFix: Boolean = true,
        lat: Double = 55.0,
        lon: Double = 37.0,
        hotCold: String? = null,
        mode: String? = "COLD",
    ): String {
        val sb = StringBuilder("{\"t\":").append(tMs)
        sb.append(",\"nodeNum\":3156249037")
        sb.append(",\"rssi\":-95")
        if (withFix) {
            sb.append(",\"lat\":").append(lat)
            sb.append(",\"lon\":").append(lon)
        }
        if (mode != null) sb.append(",\"mode\":\"").append(mode).append('"')
        if (hotCold != null) sb.append(",\"hotCold\":\"").append(hotCold).append('"')
        sb.append('}')
        return sb.toString()
    }

    @Test
    fun `empty log yields no fixes and no packets`() {
        val r = SessionReplay.replay("")
        assertEquals(0, r.packetCount)
        assertNull(r.ownFixMaxGapS)
        assertFalse(r.gpsDead)
        assertFalse(r.hotColdTimeMode)
    }

    /**
     * The field-failure signature: packets every ~12 s, but the own fix stops
     * arriving. The gap must be measured and flagged dead.
     */
    @Test
    fun `packets with a 3600 s fix gap are flagged GPS_DEAD`() {
        val lines = ArrayList<String>()
        // 5 fixes in the first 60 s, then a long dead stretch with live packets.
        for (i in 0 until 5) lines += packetLine(tMs = 1_000_000L + i * 12_000L)
        val deadStart = 1_060_000L
        // Packets keep arriving for an hour with no lat/lon at all.
        for (i in 0 until 300) {
            lines += packetLine(tMs = deadStart + i * 12_000L, withFix = false)
        }
        val r = SessionReplay.replay(lines.joinToString("\n"))

        assertTrue("packets must be counted", r.packetCount > 300)
        val gap = r.ownFixMaxGapS
        assertTrue(
            "expected a gap over 3500 s, got $gap",
            gap != null && gap > 3500L,
        )
        assertTrue("GPS must be flagged dead", r.gpsDead)
    }

    /** A healthy session: fixes keep coming, gap stays small, not dead. */
    @Test
    fun `healthy session is not flagged dead`() {
        val lines = (0 until 50).map { packetLine(tMs = 1_000_000L + it * 12_000L) }
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertEquals(50, r.packetCount)
        // Packets are 12 s apart, so the fix-to-fix gap is exactly 12 s.
        assertEquals("gap must equal the 12 s ping period", 12L, r.ownFixMaxGapS)
        assertFalse(r.gpsDead)
    }

    /**
     * No fix at all, but the session lasted longer than the threshold: the
     * subscription never came up — still dead.
     */
    @Test
    fun `session without any fix but long enough is dead`() {
        val lines = (0 until 20).map { packetLine(tMs = 1_000_000L + it * 12_000L, withFix = false) }
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertNull(r.ownFixMaxGapS)
        assertTrue("long fix-less session must be dead", r.gpsDead)
    }

    /** A short fix-less session is not yet dead — the first fix may just be late. */
    @Test
    fun `short fix-less session is not dead`() {
        val lines = (0 until 5).map { packetLine(tMs = 1_000_000L + it * 12_000L, withFix = false) }
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertFalse(r.gpsDead)
    }

    /** The NEW expected behaviour for a GPS-dead session: TIME-mode windows. */
    @Test
    fun `TIME mode hotcold line is detected`() {
        val lines = listOf(
            packetLine(tMs = 1_000_000L, withFix = false, hotCold = "FLAT;mode=TIME;d=null;prev=null;curr=null;cells=0"),
            packetLine(tMs = 1_012_000L, withFix = false, hotCold = "FLAT;mode=TIME;d=null;prev=null;curr=null;cells=0"),
        )
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertTrue(r.hotColdTimeMode)
    }

    /** DIST-mode sessions must NOT report the TIME fallback. */
    @Test
    fun `DIST mode hotcold line is not TIME`() {
        val lines = listOf(
            packetLine(tMs = 1_000_000L, hotCold = "APPROACH;mode=DIST;d=4.1;prev=-100;curr=-96;cells=12"),
        )
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertFalse(r.hotColdTimeMode)
    }

    /** Distinct modes are collected in first-seen order. */
    @Test
    fun `modes are collected in order`() {
        val lines = listOf(
            packetLine(tMs = 1_000_000L, mode = "COLD"),
            packetLine(tMs = 1_012_000L, mode = "GO_TO"),
            packetLine(tMs = 1_024_000L, mode = "COLD"),
        )
        val r = SessionReplay.replay(lines.joinToString("\n"))
        assertEquals(listOf("COLD", "GO_TO"), r.modes)
    }

    /** A map-snapshot line carries the fix age and must not be counted as a packet. */
    @Test
    fun `map-snapshot events are not packets`() {
        val snap = "{\"t\":1000000,\"event\":\"map-snapshot\",\"mapSnapshot\":\"plotApprox=55,37;own=55,37,age=3s\"}"
        val r = SessionReplay.replay(listOf(snap, packetLine(tMs = 1_012_000L)).joinToString("\n"))
        assertEquals(1, r.packetCount)
    }

    /** summary() must mention the gap metric by name (it is the field-facing number). */
    @Test
    fun `summary contains the gap metric name`() {
        val lines = (0 until 5).map { packetLine(tMs = 1_000_000L + it * 12_000L) }
        val s = SessionReplay.replay(lines.joinToString("\n")).summary()
        assertTrue("summary must contain own_fix_max_gap_s, got: $s", s.contains("own_fix_max_gap_s="))
        assertTrue(s.contains("gpsDead="))
    }


    // ── v5 §2/§9: отчёт — печать таблицы и запись build/reports/replay.md ────

    /**
     * §2: отчёт печатается в этот тест и пишется в build/reports/replay.md.
     *
     * Тест намеренно НЕ падает на непройденных метриках приёмки: на этапе −1
     * (baseline) метрики заведомо не достигнуты, а красная сборка скрыла бы саму
     * таблицу. Пороги приёмки проверяются в ZonedArbitrationTest/ContinuousArrowTest
     * после P0–P1; здесь фиксируется числовой baseline «до».
     */
    @Test
    fun `prints the acceptance table and writes build-reports-replay-md`() {
        val jsonl = fieldLog() ?: return // ресурс отсутствует — отчёт не строится
        val table = SessionReplay.acceptanceTable(jsonl)

        // §9: три колонки — field-log (справка) / sim-legacy / sim-v3 (сравнение).
        assertTrue("table must have a header, got: $table", table.contains("| metric | field-log | sim-legacy | sim-v3 |"))
        assertTrue("table must list the arrow share", table.contains("arrow share (walking)"))
        assertTrue("table must list the CLOSE/FOUND nulls", table.contains("null arrow CLOSE/FOUND"))
        assertTrue("assumptions must be printed", table.contains("Assumptions:"))

        val out = File("build/reports/replay.md")
        out.parentFile?.mkdirs()
        out.writeText(
            "# Replay report — session-20261227-123436\n\n" +
                "Generated by SessionReplayTest. Baseline (stage −1) numbers.\n\n" +
                table,
        )
        assertTrue("report file must exist", out.exists())
        assertTrue("report must not be empty", out.length() > 0L)

        println("\n" + table)
    }

    /**
     * §2: baseline-таблица field-log по реальному логу. Числа печатаются, а не
     * подставляются оценками; тест падает только если лог не разобрался вовсе.
     */
    @Test
    fun `field log baseline numbers are computed`() {
        val jsonl = fieldLog() ?: return
        val events = SessionReplay.parse(jsonl)
        val usable = events.count { it.usable }
        val walking = events.count { it.walking }
        val first = events.firstOrNull()?.t
        val last = events.lastOrNull()?.t

        assertTrue("field log must parse to events", events.isNotEmpty())
        assertTrue("field log must contain usable packets", usable > 0)
        assertTrue("walking segment must be non-empty", walking > 0)
        assertTrue("timestamps must be ordered", first != null && last != null && last >= first)

        val r = SessionReplay.replay(jsonl)
        println(
            "\n[field-log baseline] lines=${events.size} usable=$usable walking=$walking " +
                "packets=${r.packetCount} firstT=$first lastT=$last " +
                "spanMin=${(if (first != null && last != null) (last - first) / 60000.0 else 0.0)} " +
                "gpsDead=${r.gpsDead} hotColdTimeMode=${r.hotColdTimeMode} modes=${r.modes}",
        )
    }

    /** Чтение полевого лога из test-resources; null, когда файл не положен. */
    private fun fieldLog(): String? =
        javaClass.classLoader?.getResourceAsStream("replay/session-20261227-123436.jsonl.txt")
            ?.bufferedReader()?.use { it.readText() }

    // ── Полевой лог session-20261228-135328: активный поиск до выключения маяка ──

    /**
     * Прогон полевого лога session-20261228-135328 через [SessionReplay.simulate]:
     * сравнительная таблица field-log / sim-legacy / sim-v3 печатается в консоль
     * и сохраняется в build/reports/replay-20261228.md.
     *
     * Тест намеренно НЕ падает на непройденных метриках приёмки (та же схема,
     * что и у baseline-теста выше): красная сборка скрыла бы саму таблицу.
     * Падает только если лог не разобрался вовсе.
     */
    @Test
    fun replayFieldLog20261228() {
        val jsonl = javaClass.classLoader
            ?.getResourceAsStream("replay/session-20261228-135328.jsonl.txt")
            ?.bufferedReader()?.use { it.readText() }
        if (jsonl == null) {
            println("[replayFieldLog20261228] ресурс replay/session-20261228-135328.jsonl.txt отсутствует — отчёт не строится")
            return
        }

        val events = SessionReplay.parse(jsonl)
        assertTrue("field log must parse to events", events.isNotEmpty())

        val table = SessionReplay.acceptanceTable(jsonl)

        // Три колонки обязательны (§9) — таблица без шапки не рендерится.
        assertTrue("table must have a header, got: $table", table.contains("| metric | field-log | sim-legacy | sim-v3 |"))
        assertTrue("table must list the arrow share", table.contains("arrow share (walking)"))
        assertTrue("table must list the CLOSE/FOUND nulls", table.contains("null arrow CLOSE/FOUND"))
        assertTrue("assumptions must be printed", table.contains("Assumptions:"))

        val out = File("build/reports/replay-20261228.md")
        out.parentFile?.mkdirs()
        out.writeText(
            "# Replay report — session-20261228-135328\n\n" +
                "Generated by SessionReplayTest.replayFieldLog20261228. " +
                "Активный поиск до выключения маяка.\n\n" +
                table + "\n" + regimeTimeline(jsonl),
        )
        assertTrue("report file must exist", out.exists())
        assertTrue("report must not be empty", out.length() > 0L)

        // Сводка сессии + разбивка по режимам (только в консоль; в отчёт — таблица).
        println("\n" + table)
        println(regimeTimeline(jsonl))
    }

    /**
     * Разбивка usable-пакетов по режимам sim-v3 (тот же прогон, что и внутри
     * [SessionReplay.simulate]): доля стрелки на режим и время в каждом режиме.
     * Нужна для разбора «как отработали BOOTSTRAP/ZONE_GUIDE/NEAR_ZONE/PROXIMITY».
     */
    private fun regimeTimeline(jsonl: String): String {
        val events = SessionReplay.parse(jsonl)
        val engine = NavigatorEngine()
        engine.selectedNode = events.firstNotNullOfOrNull { it.nodeNum }
        var regime = Regime.BOOTSTRAP
        var proxEnter = 0
        var proxExit = 0
        var nearRssi = 0
        var lastT: Long? = null
        val usableMs = HashMap<Regime, Long>()
        val usableCount = HashMap<Regime, Int>()
        val arrows = HashMap<Regime, Int>()
        for (ev in events) {
            if (ev.snapshot) {
                val o = ev.ownLat
                val n = ev.ownLon
                if (o != null && n != null) {
                    engine.onOwnFix(OwnFix(lat = o, lon = n, accuracyM = 10.0f, speedMps = 0.0f, tsMs = ev.t))
                }
                continue
            }
            ev.heading?.let { engine.setHeading(it, wallClockMs = ev.t) }
            val node = ev.nodeNum
            if (node != null && ev.rssi != null) {
                engine.onSample(
                    MeshSample(
                        nodeNum = node, rssiDb = ev.rssi.toInt(), snr = ev.snr,
                        hops = ev.hops ?: 0, viaMqtt = false, portNum = 0,
                        position = null, rxTimeSec = ev.t / 1000L, packetId = ev.packetId?.toInt() ?: 0,
                    ),
                    nowMs = ev.t,
                )
            }
            engine.debugTick(ev.t)
            if (!ev.usable) continue
            val s = ev.s
            if (s != null && s >= NavigatorEngine.PROXIMITY_CLOSE_DBM) proxEnter++ else proxEnter = 0
            if (s != null && s < NavigatorEngine.PROXIMITY_EXIT_DBM) proxExit++ else proxExit = 0
            if (s != null && s >= NavigatorEngine.REGIME_NEAR_RSSI_ENTER) nearRssi++ else nearRssi = 0
            regime = RegimeArbiter.decideRegime(
                inputs = engine.debugSnapshot(ev.t), nowMs = ev.t, currentRegime = regime,
                proxEnterStreak = proxEnter, proxExitStreak = proxExit, nearRssiStreak = nearRssi,
            )
            if (ev.walking) {
                usableCount[regime] = (usableCount[regime] ?: 0) + 1
                if (lastT != null) usableMs[regime] = (usableMs[regime] ?: 0L) + (ev.t - lastT).coerceAtLeast(0L)
                val d = RegimeArbiter.decideArrow(engine.debugSnapshot(ev.t), regime, ev.t)
                if (d.bearing != null) arrows[regime] = (arrows[regime] ?: 0) + 1
                lastT = ev.t
            }
        }
        return buildString {
            append("### Sim-v3 regime breakdown (usable walking packets)\n\n")
            append("| regime | usable packets | arrow share | ~time (min) |\n|---|---|---|---|\n")
            for (r in Regime.entries) {
                val n = usableCount[r] ?: 0
                val a = arrows[r] ?: 0
                val share = if (n > 0) String.format(java.util.Locale.ROOT, "%.1f%%", a * 100.0 / n) else "n/a"
                val mins = String.format(
                    java.util.Locale.ROOT, "%.1f",
                    ((usableMs[r] ?: 0L) / 60_000.0),
                )
                append("| ").append(r.name).append(" | ").append(n).append(" | ").append(share)
                append(" | ").append(mins).append(" |\n")
            }
        }
    }
}
