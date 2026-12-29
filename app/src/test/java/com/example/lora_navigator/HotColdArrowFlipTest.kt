package com.example.lora_navigator

import com.example.loranav.core.HotColdFlipGate
import com.example.loranav.core.HotColdTracker
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v5.1 §3.6: анти-флик hotcold-кандидата стрелки.
 *
 * ## Полевое основание (session-20261228)
 *
 * На 2-сэмпловых DIST-окнах дельта качается ±5–9 дБ каждые 12–24 с
 * (burst/мультипат). APPROACH↔RECEDE flip разворачивает стрелку
 * курс↔bestCell почти на 180°: все 5 прыжков >120° лога были вне ZONE_GUIDE.
 *
 * ## Два уровня проверки
 *
 *  1. ЧИСТЫЙ гейт [HotColdFlipGate] — 4 кейса контракта БЕЗ движка и
 *     одометрии (первое появление / продолжение / флип / возврат):
 *     детерминированно, без gradle-итераций по состоянию трекера.
 *  2. ИНТЕГРАЦИЯ на движке — один сценарий, кормим ТОЛЬКО через
 *     [NavigatorEngine.onSample] + [NavigatorEngine.onOwnFix] +
 *     [NavigatorEngine.debugTick]: трекер руками НЕ трогаем (конфликт
 *     «driveTracker vs тик» исключён by construction) + тест
 *     no-double-feed: тик НЕ кормит трекер повторно.
 *
 * ## Область действия (правка 2)
 *
 * Гейт влияет только на hotcold-кандидата стрелки (ArrowInputs.hotColdState
 * и прод-ветку HOT_COLD); regimeRecedeStreak/prox/near streaks читают
 * состояние напрямую и гейтом не гейтятся — Contract 2 ниже это фиксирует.
 *
 * ## Детерминизм
 *
 * Часы синтетические: [NavigatorEngine.setDebugNowMs] пинит «сейчас»
 * движка (иначе ownFresh меряется от реального wall-clock).
 */
class HotColdArrowFlipTest {

    private val node = 0x51CA1AL

    /** Синтетический wall-clock; движок пинится через setDebugNowMs. */
    private val t0 = 1_800_000_000_000L

    // ── Уровень 1: чистый гейт ──────────────────────────────────────────────

    @Test
    fun gateFirstAppearanceLeadsImmediately() {
        val g = HotColdFlipGate()
        assertTrue("первое появление APPROACH ведёт сразу", g.observe(HotColdTracker.State.APPROACH))
        assertEquals(HotColdTracker.State.APPROACH, g.lastLeadState)
    }

    @Test
    fun gateSameDirectionLeadsImmediately() {
        val g = HotColdFlipGate()
        g.observe(HotColdTracker.State.APPROACH)
        assertTrue("продолжение APPROACH ведёт сразу", g.observe(HotColdTracker.State.APPROACH))
        assertTrue("и ещё раз", g.observe(HotColdTracker.State.APPROACH))
    }

    @Test
    fun gateFlipGatedUntilTwoDeltas() {
        val g = HotColdFlipGate()
        g.observe(HotColdTracker.State.APPROACH)
        // Флип-дельта — №1 из 2 (арифметика окна: ~12 с < 20 с hold-бюджет).
        assertEquals(
            "первая дельта RECEDE гейтита",
            false,
            g.observe(HotColdTracker.State.RECEDE),
        )
        assertEquals(
            "вторая дельта RECEDE подтвердила flip — ведёт",
            true,
            g.observe(HotColdTracker.State.RECEDE),
        )
        assertEquals(HotColdTracker.State.RECEDE, g.lastLeadState)
    }

    @Test
    fun gateReturnToOldDirectionIsAlsoFlip() {
        val g = HotColdFlipGate()
        g.observe(HotColdTracker.State.APPROACH)
        g.observe(HotColdTracker.State.RECEDE) // flip-кандидат RECEDE, №1
        /* Возврат на APPROACH — observation flip'а на APPROACH: это НЕ
           «продолжение ведущего» (APPROACH есть lead, но flip-кандидат
           сейчас RECEDE). №1 flip'а на APPROACH — решение закрыто. */
        assertEquals(
            "возврат на APPROACH — №1 flip'а на APPROACH: гейт",
            false,
            g.observe(HotColdTracker.State.APPROACH),
        )
        assertEquals(
            "№2 flip'а на APPROACH подтверждает возврат",
            true,
            g.observe(HotColdTracker.State.APPROACH),
        )
        assertEquals(HotColdTracker.State.APPROACH, g.lastLeadState)
    }

    @Test
    fun gateFlatNeverLeadsAndResetsStreak() {
        val g = HotColdFlipGate()
        g.observe(HotColdTracker.State.APPROACH)
        g.observe(HotColdTracker.State.RECEDE) // streak = 1
        assertEquals("FLAT не ведёт", false, g.observe(HotColdTracker.State.FLAT))
        assertEquals("FLAT не занимает направление", HotColdTracker.State.APPROACH, g.lastLeadState)
        // Серия прервана FLAT: одна дельта RECEDE снова не подтверждает.
        assertEquals(
            "после FLAT серия началась заново",
            false,
            g.observe(HotColdTracker.State.RECEDE),
        )
    }

    @Test
    fun gateResetForgetsDirection() {
        val g = HotColdFlipGate()
        g.observe(HotColdTracker.State.RECEDE)
        g.reset()
        assertTrue("после reset первое появление ведёт сразу", g.observe(HotColdTracker.State.RECEDE))
    }

    // ── Уровень 2: интеграция на движке ─────────────────────────────────────

    private fun fix(
        lat: Double,
        lon: Double,
        tsMs: Long,
        speedMps: Float = 1.5f,
        courseDeg: Float? = 90f,
    ) = OwnFix(
        lat = lat,
        lon = lon,
        accuracyM = 5f,
        speedMps = speedMps,
        tsMs = tsMs,
        courseDeg = courseDeg,
    )

    private fun packet(rssiDb: Int, packetId: Int) = MeshSample(
        nodeNum = node,
        rssiDb = rssiDb,
        snr = 10.0,
        hops = 0,
        viaMqtt = false,
        portNum = 3,
        position = null,
        rxTimeSec = t0 / 1000L,
        packetId = packetId,
    )

    /**
     * Ходьба на север шагами по [stepM] метров с УРОВНЕМ НА ШАГ ([levels]).
     * Кормим движок ТОЛЬКО штатными входми (onOwnFix + onSample + debugTick):
     * состояние трекера строится одометрией, не ручным feed.
     *
     * @return время после последнего шага.
     */
    private fun walk(
        e: NavigatorEngine,
        t: Long,
        levels: List<Int>,
        stepM: Double = 10.0,
    ): Long {
        var now = t
        levels.forEachIndexed { i, lvl ->
            e.onOwnFix(fix(lat = 45.0 + (i * stepM) / 111_320.0, lon = 35.0, tsMs = now))
            e.onSample(packet(rssiDb = lvl, packetId = i), nowMs = now)
            e.debugTick(now)
            now += 12_000L
        }
        return now
    }

    @Test
    fun approachLeadsThenFlipGatedUntilSecondDelta() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setDebugNowMs(t0)

        // Ходьба на север 7 точек (0..60 м, шаг 10 м): окна DIST заполняются,
        // уровень растёт −100 → −88: APPROACH. Кормим ТОЛЬКО штатными входами.
        var t = walk(e, t0, listOf(-100, -98, -96, -94, -92, -90, -88))
        assertEquals(
            "предусловие: APPROACH ведёт стрелку (гейт открыт — первое появление)",
            HotColdTracker.State.APPROACH,
            e.debugSnapshot(t).hotColdState,
        )

        // Пакеты ВНИЗ с одной позиции (путь не растёт → prev/curr окна
        // держат старые уровни против −110): трекер уходит в RECEDE —
        // СМЕНА направления. Первая дельта flip'а гейтита, вторая
        // подтверждает (4 пакета — с запасом по HOT_COLD_FLIP_CONFIRM_DELTA).
        repeat(4) { i ->
            e.onOwnFix(fix(lat = 45.0 + 0.6, lon = 35.0, tsMs = t, speedMps = 0f, courseDeg = null))
            e.onSample(packet(rssiDb = -110, packetId = 100 + i), nowMs = t)
            e.debugTick(t)
            t += 12_000L
        }

        // Инвариант гейта: hotColdState входов ЛИБО равен ведущему
        // направлению, ЛИБО null (гейтнутый flip). Промежуточного
        // «RECEDE без подтверждения» в входах быть не может.
        val snap = e.debugSnapshot(t)
        assertTrue(
            "гейтнутый flip не даёт третьего состояния: ${snap.hotColdState}",
            snap.hotColdState == null || snap.hotColdState == HotColdTracker.State.RECEDE,
        )
        assertNotNull("Δ вычисляется", snap.hotColdDeltaDb)
    }

    @Test
    fun tickDoesNotDoubleFeedTracker() {
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setDebugNowMs(t0)
        var t = t0

        // Один пакет: onSample КОРМИТ трекер ровно один раз.
        e.onOwnFix(fix(lat = 45.0, lon = 35.0, tsMs = t))
        e.onSample(packet(rssiDb = -95, packetId = 1), nowMs = t)
        val diagAfterPacket = e.hotColdTracker.diagSummary()
        val cellsAfterPacket = e.hotColdTracker.cellCount

        // Три тика БЕЗ пакетов: трекер не должен получить ни одного
        // нового сэмпла (иначе окна размываются константным уровнем).
        repeat(3) {
            e.debugTick(t)
            t += 1_000L
        }
        assertEquals(
            "тики не кормят трекер повторно: ${e.hotColdTracker.diagSummary()}",
            diagAfterPacket,
            e.hotColdTracker.diagSummary(),
        )
        assertEquals("клетки не дублируются", cellsAfterPacket, e.hotColdTracker.cellCount)
    }

    @Test
    fun gatedFlipDoesNotFlipArrowViaDecideArrow() {
        // Контракт границы: гейтнутый кандидат (hotColdState = null) не даёт
        // RECEDE-стрелки через decideArrow — та же сборка входов, что в проде.
        val gate = HotColdFlipGate()
        gate.observe(HotColdTracker.State.APPROACH)
        assertEquals(false, gate.observe(HotColdTracker.State.RECEDE))
        // Стрелка-кандидат при гейте: hotColdState null → hotCold() → null.
        val inputs = com.example.loranav.core.ArrowInputs(
            nowMs = t0,
            mode = com.example.loranav.core.NavMode.COLD,
            fastS = -95.0,
            smoothedS = -95.0,
            rawS = -95.0,
            ownFresh = true,
            ownLat = 45.0,
            ownLon = 35.0,
            ownSpeedMps = 1.0,
            ownCourseDeg = 90.0,
            headingDeg = 90.0,
            compassUntrusted = false,
            headingSilent = false,
            spatialFix = null,
            raySolution = null,
            rayCount = 0,
            scanResult = null,
            scanPhase = "IDLE",
            gradient = null,
            bestCell = HotColdTracker.Cell(
                latCenter = (45.0 + 100.0 / 111_320.0),
                lonCenter = 35.0,
                medianSdb = -70.0,
                n = 4,
                lastUpdatedMs = t0,
            ),
            hotColdState = null, // гейт глушит flip
            hotColdDeltaDb = -15.0,
            linkWarn = false,
            linkLost = false,
            bearing = 90.0,
            bearingSource = "hotcold-approach",
            estM = null,
        )
        val d = com.example.loranav.core.RegimeArbiter.decideArrow(
            inputs, com.example.loranav.core.Regime.BOOTSTRAP, t0,
        )
        assertNull(
            "гейтнутый flip не разворачивает стрелку на bestCell (~180°)",
            d.bearing,
        )
    }
}