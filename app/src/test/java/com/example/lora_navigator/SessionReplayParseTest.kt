package com.example.lora_navigator

import com.example.loranav.core.ArrowInputs
import com.example.loranav.core.NavMode
import com.example.loranav.core.Regime
import com.example.loranav.core.RegimeArbiter
import com.example.loranav.core.SessionReplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5 §8: SessionReplayParseTest — парсинг полевого JSONL и реконструкция.
 *
 * Проверяет именно то, что сломалось в baseline: [SessionReplay.findKey] требовал
 * `{`/`,`/` ` перед ключом, а полевой писатель пишет строки БЕЗ обрамляющих
 * скобок (первый байт файла — `"`). Из-за этого [SessionReplay.replay] на
 * реальном логе возвращал packetCount = 0: весь отчёт был пуст, а тесты были
 * зелёными (фикстуры в SessionReplayTest собираются со скобками).
 *
 * Две группы: inline-jsonl (детерминированные фикстуры) и field-log (реальный
 * session-20261227-123436.jsonl.txt; пропускается, если файла нет).
 */
class SessionReplayParseTest {

    /** Строка пакета в форме полевого писателя — БЕЗ обрамляющих скобок. */
    private val packetLine =
        "\"t\":1798370345005,\"nodeNum\":3930582217,\"packetId\":-1208271733," +
            "\"rssi\":-77,\"snr\":6.5,\"S\":-77.87736039420676,\"hops\":0," +
            "\"heading\":199.130100668007,\"omega\":-1.346046883153175," +
            "\"lat\":47.47380914,\"lon\":40.06927235,\"acc\":9.935046195983887," +
            "\"speed\":1.0499999523162842,\"mode\":\"COLD\",\"scanPhase\":\"IDLE\"," +
            "\"binsFilled\":0,\"hotCold\":\"FLAT;mode=DIST;d=null;prev=null;curr=null;cells=1\""

    private val snapshotLine =
        "\"t\":1798370346005,\"event\":\"map-snapshot\"," +
            "\"mapSnapshot\":\"plotApprox=47,48741,40,08005;own=47,48743,40,08010,age=26s;" +
            "target=null,valid=false;streak=0;\""

    @Test
    fun parseReadsBraceLessPacketLine() {
        val e = SessionReplay.parse(packetLine).single()
        assertEquals(1798370345005L, e.t)
        assertEquals(false, e.snapshot)
        assertEquals(3930582217L, e.nodeNum)
        // rssi хранится как Double (лог пишет -77, но поле — дробное).
        assertEquals(-77.0, e.rssi!!, 1e-9)
        assertEquals(6.5, e.snr)
        assertEquals(0, e.hops)
        assertEquals("COLD", e.mode)
        assertEquals("IDLE", e.scanPhase)
        assertEquals(47.47380914, e.lat!!, 1e-9)
        assertEquals(40.06927235, e.lon!!, 1e-9)
        assertTrue(e.usable)
    }

    @Test
    fun parseReadsSnapshotWithCommaDecimals() {
        val e = SessionReplay.parse(snapshotLine).single()
        assertTrue(e.snapshot)
        // Запятая — десятичный разделитель: 47,48743 → 47.48743.
        assertEquals(47.48743, e.ownLat!!, 1e-9)
        assertEquals(40.08010, e.ownLon!!, 1e-9)
        assertEquals(26.0, e.ownAgeS!!, 1e-9)
        assertEquals(0, e.streak)
        assertEquals(false, e.targetValid)
        assertNull(e.targetLat)
    }

    @Test
    fun parseMarksRelayedAndRejectedUnusable() {
        val relayed = packetLine.replace("\"hops\":0", "\"hops\":2")
        val rejected = packetLine + ",\"reject\":\"burst_fade\""
        assertTrue(SessionReplay.parse(relayed).single().usable.not())
        assertTrue(SessionReplay.parse(rejected).single().usable.not())
    }

    @Test
    fun parseWalkingFlagFollowsSpeedThreshold() {
        val slow = packetLine.replace("\"speed\":1.0499999523162842", "\"speed\":0.2")
        assertTrue(SessionReplay.parse(packetLine).single().walking)
        assertTrue(SessionReplay.parse(slow).single().walking.not())
    }

    @Test
    fun parseSkipsTruncatedFinalLine() {
        /* Полевой лог обрывается на середине строки (писатель убит). Строка без
           ключа "t" не имеет момента времени — она обязана быть пропущена, а не
           уронить разбор. Строка С "t", но обрыв внутри mapSnapshot, парсится
           как снимок с пустыми полями: момент времени у неё есть, и терять его
           было бы хуже, чем оставить null-координаты. */
        val noTime = "\"event\":\"map-snapshot\",\"mapSnapshot\":\"plotAp"
        assertEquals(1, SessionReplay.parse(packetLine + "\n" + noTime).size)

        val cutAfterT = "\"t\":1798373954583,\"event\":\"map-snapshot\",\"mapSnapshot\":\"plotAp"
        val events = SessionReplay.parse(packetLine + "\n" + cutAfterT)
        assertEquals(2, events.size)
        assertTrue(events[1].snapshot)
        assertNull(events[1].ownLat)
    }

    @Test
    fun replayIsNoLongerBlindOnBraceLessLog() {
        // Регрессия baseline: replay() возвращал packetCount = 0 на реальном логе.
        val report = SessionReplay.replay(packetLine + "\n" + snapshotLine)
        assertEquals(1, report.packetCount)
        assertEquals(1798370345005L, report.firstPacketMs)
        assertTrue(report.modes.contains("COLD"))
    }

    @Test
    fun simulateIsDeterministicAndReportsBothColumns() {
        val jsonl = (packetLine + "\n" + snapshotLine + "\n").repeat(3)
        val legacy = SessionReplay.simulate(jsonl, zonedArbiter = false)
        val v3 = SessionReplay.simulate(jsonl, zonedArbiter = true)
        assertEquals("sim-legacy", legacy.column)
        assertEquals("sim-v3", v3.column)
        val again = SessionReplay.simulate(jsonl, zonedArbiter = true)
        assertEquals(v3.arrowShareWalking, again.arrowShareWalking)
        assertEquals(v3.nullArrowCloseFound, again.nullArrowCloseFound)
        assertEquals(v3.bearingJumps120, again.bearingJumps120)
        assertTrue(v3.assumptions.isNotEmpty())
    }

    @Test
    fun reportTableRendersThreeColumns() {
        /* reportTable — одна строка таблицы; заголовок печатает acceptanceTable
           один раз, иначе таблица из N строк имела бы N шапок и не рендерилась. */
        val row = SessionReplay.reportTable("arrow share", "12.5%", "88.0%")
        assertEquals("| arrow share | 12.5% | 88.0% |\n", row)

        /* §9 требует ТРИ колонки: field-log / sim-legacy / sim-v3. */
        val row3 = SessionReplay.reportTable("arrow share", "63.7%", "68.0%", "77.6%")
        assertEquals("| arrow share | 63.7% | 68.0% | 77.6% |\n", row3)

        val table = SessionReplay.acceptanceTable(packetLine)
        assertTrue(table.contains("| metric | field-log | sim-legacy | sim-v3 |"))
        assertTrue(table.contains("|---|---|---|---|"))
        assertEquals(
            "header must appear exactly once",
            1,
            Regex("""\| metric \| field-log \| sim-legacy \| sim-v3 \|""").findAll(table).count(),
        )
    }

    @Test
    fun regimeArbiterPicksProximityOnFoundMode() {
        val inputs = ArrowInputs(
            nowMs = 0L, mode = NavMode.FOUND, fastS = -40.0, smoothedS = -40.0,
            rawS = -40.0, ownFresh = true, ownLat = 47.0, ownLon = 40.0,
            ownSpeedMps = 0.0, ownCourseDeg = null, headingDeg = 0.0,
            compassUntrusted = false, headingSilent = false, spatialFix = null,
            raySolution = null, rayCount = 0, scanResult = null, scanPhase = "IDLE",
            gradient = null, bestCell = null, hotColdState = null,
            hotColdDeltaDb = null, linkWarn = false, linkLost = false,
            bearing = null, bearingSource = null, estM = null,
        )
        val regime = RegimeArbiter.decideRegime(
            inputs = inputs, nowMs = 0L, currentRegime = Regime.BOOTSTRAP,
            proxEnterStreak = 0, proxExitStreak = 0, nearRssiStreak = 0,
        )
        assertEquals(Regime.PROXIMITY, regime)
    }

    @Test
    fun eventTypeIsPublicApi() {
        val e: SessionReplay.Event = SessionReplay.parse(packetLine).single()
        assertNotNull(e.t)
    }

    // ── field-log: реальный лог (пропуск, если файла нет) ────────────────────

    private fun fieldLog(): String? =
        javaClass.classLoader
            ?.getResourceAsStream("replay/session-20261227-123436.jsonl.txt")
            ?.bufferedReader()?.use { it.readText() }

    @Test
    fun fieldLogParsesEveryLine() {
        val text = fieldLog() ?: return
        val events = SessionReplay.parse(text)
        assertTrue(events.isNotEmpty())
        val packets = events.count { !it.snapshot }
        val snapshots = events.count { it.snapshot }
        assertTrue(packets > 0)
        assertTrue(snapshots > 0)
        val report = SessionReplay.replay(text)
        assertEquals(packets, report.packetCount)
        assertNotNull(report.firstPacketMs)
        assertNotNull(report.lastPacketMs)
        assertTrue(report.lastPacketMs!! > report.firstPacketMs!!)
        assertTrue(events.count { it.usable } > 0)
        assertTrue(events.count { it.walking } > 0)
    }

    @Test
    fun fieldLogSimulatesInBothColumns() {
        val text = fieldLog() ?: return
        val legacy = SessionReplay.simulate(text, zonedArbiter = false)
        val v3 = SessionReplay.simulate(text, zonedArbiter = true)
        assertTrue(legacy.usableWalking > 0)
        assertEquals(v3.usableWalking, legacy.usableWalking)
        assertTrue(v3.assumptions.any { it.contains("rays") })
        assertTrue(v3.assumptions.any { it.contains("gradient") })
    }
}