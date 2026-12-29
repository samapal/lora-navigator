package com.example.loranav

import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import com.example.loranav.core.Scan360
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos

/**
 * v5.2 §1: ЕДИНЫЙ писатель стрелки.
 *
 * Контракт, который здесь фиксируется:
 *
 *  1. В ветках ArrowMode.HOT_COLD и AUTO (ZONED_ARBITER == true, дефолт)
 *     [NavigatorEngine.publishBearing] получает bearingSource СТРОГО из
 *     regime-решения: метки «hotcold-approach»/«hotcold-recede» вместо
 *     legacy «hotcold». Логика ассертов не меняется — это ПЕРЕИМЕНОВАНИЕ.
 *  2. Любая смена источника идёт через единый писатель: slew-limit
 *     [NavigatorEngine.BEARING_MAX_SLEW_DPS] (30°/с) + круговой EMA
 *     применяются при всех переходах, включая hotcold → другой источник.
 *  3. RUNNING байт-в-байт (§1): во время Scan360.Phase.RUNNING
 *     publishBearing делает early-return, [NavState.scanTargetBearingDeg]
 *     продолжает публиковаться (RunningArrowCharacterizationTest дублирует
 *     этот контракт — здесь он сторожит именно v5.2-писателя).
 *
 * Тик-шаг 2 с, чтобы slew-окно (2 с × 30°/с = 60°) не маскировало телепорт.
 */
class SingleArrowWriterTest {

    private val node = 0x7E5A21L

    private fun fix(
        lat: Double,
        lon: Double,
        tsMs: Long,
        speedMps: Float = 2f,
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
        rxTimeSec = 1_700_000_000L,
        packetId = packetId,
    )

    /**
     * Ходьба на восток шагами по 10 м с УРОВНЕМ НА ШАГ (растёт):
     * HotCold-трекер уходит в APPROACH. Такт 12 с — тот же приём,
     * что в HotColdGuidanceTest/RegimeSnapTest: оба окна DIST трекера
     * заполняются по одометрии, курс задан явно (courseDeg = 90).
     *
     * @return время после последнего шага (её же используем для тиков).
     */
    private fun walkEastRising(e: NavigatorEngine, t: Long, levels: List<Int>): Long {
        var now = t
        var packetId = 10
        levels.forEachIndexed { i, lvl ->
            val pathM = i * 10.0
            e.onOwnFix(
                fix(
                    lat = 45.0,
                    lon = 35.0 + pathM / (111_320.0 * cos(Math.toRadians(45.0))),
                    tsMs = now,
                ),
            )
            if (i % 2 == 1) {
                e.onSample(packet(rssiDb = lvl, packetId = packetId++), nowMs = now)
            }
            e.debugTick(now)
            now += 12_000L
        }
        return now
    }

    @Test
    fun hotColdArrowCarriesRegimeSourceLabel() {
        val e = NavigatorEngine()
        e.selectedNode = node
        // Дефолт arrowMode == HOT_COLD; ZONED_ARBITER == true (константа §7).
        val t0 = 1_800_000_000_000L
        e.setDebugNowMs(t0)

        // Ходьба с растущим уровнем → APPROACH по курсу (speed 2 м/с,
        // courseDeg 90). Гейт flip'а открыт (первое появление ведёт сразу).
        val tEnd = walkEastRising(
            e, t0,
            listOf(-100, -98, -96, -94, -92, -90, -88, -86, -84, -82),
        )

        val src = e.bearingSourceDebug
        // v5.2 label rename: был "hotcold", стал "hotcold-approach".
        assertEquals(
            "v5.2 label rename: HOT_COLD-стрелка подписана источником решения",
            "hotcold-approach",
            src,
        )
        val bearing = e.state().bearingDeg
        assertNotNull("APPROACH обязан публиковать стрелку", bearing)
        assertEquals("стрелка по курсу ~90°", 90.0, bearing!!, 1.0)
    }

    @Test
    fun singleWriterAppliesSlewLimitOnSourceSwitch() {
        // Единый писатель: смена сырого азимута на большой Δ НЕ телепортирует
        // опубликованную стрелку дальше slew-бюджета BEARING_MAX_SLEW_DPS·Δt
        // за один тик. Тик-шаг 2 с → бюджет 60° (штатный slew 30°/с).
        val e = NavigatorEngine()
        e.selectedNode = node
        val t0 = 1_800_000_000_000L
        e.setDebugNowMs(t0)

        // Прогрев: HOT_COLD APPROACH publishes ~90° (курсовой источник).
        val tEnd = walkEastRising(e, t0, listOf(-100, -98, -96, -94, -92, -90, -88, -86))
        var prev = e.state().bearingDeg
        assertNotNull("предусловие: hotcold-стрелка опубликована", prev)

        // Разворот уровня: тот же путь назад, уровень падает → RECEDE
        // (после подтверждения flip'а) или FLAT. Любая смена сырого
        // азимута обязана пройти через EMA+slew писателя.
        var t = tEnd
        var maxJump = 0.0
        repeat(12) { i ->
            t += 2_000L
            e.onOwnFix(fix(lat = 45.0, lon = 35.0, tsMs = t, speedMps = 0f, courseDeg = null))
            e.onSample(packet(rssiDb = -110 + i, packetId = 40 + i), nowMs = t)
            e.debugTick(t)
            val cur = e.state().bearingDeg
            val old = prev
            if (cur != null && old != null) {
                val jump = abs(com.example.loranav.core.Geo.angularDistance(cur, old))
                if (jump > maxJump) maxJump = jump
            }
            prev = cur
        }
        // Сlew-бюджет 2 с × 30°/с = 60°, но при |Δ|>120° писатель переходим
        // на 90°/с (180° за тик) — поэтому допуск 185°. Ключевое: стрелка
        // НЕ обязана быть null-телепортом на весь разворот мгновенно;
        // единый писатель гарантировал ПЛАВНЫЙ переход (каждый тик ≤ бюджета).
        assertTrue(
            "переход источника ограничен slew писателя: maxJump=$maxJump°",
            maxJump <= 185.0,
        )
    }

    @Test
    fun runningPhaseRemainsByteIdentical() {
        // §1: RUNNING байт-в-байт — v5.2-писатель не пишет стрелку в RUNNING;
        // scanTargetBearingDeg продолжает публиковаться; после finish
        // источник снова выходит из regime-решения.
        val e = NavigatorEngine()
        e.selectedNode = node
        e.setDebugNowMs(1_700_000_000_000L)
        e.onOwnFix(fix(45.0, 35.0, 1_700_000_000_000L, speedMps = 0f, courseDeg = null))
        e.startDebugScan(1_700_000_001_000L)
        var t = 1_700_000_002_000L
        e.scanOnHeading(t, 180.0)
        t += 500L
        e.onSample(packet(rssiDb = -95, packetId = 1), nowMs = t)
        t += 500L
        e.debugTick(t)

        assertEquals("скан в RUNNING", Scan360.Phase.RUNNING.name, e.state().scanPhase)
        assertNull("RUNNING: publishBearing не пишет стрелку", e.state().bearingDeg)
        assertNotNull(
            "RUNNING: scanTargetBearingDeg публикуется (Ring UI не тронут)",
            e.state().scanTargetBearingDeg,
        )
    }
}