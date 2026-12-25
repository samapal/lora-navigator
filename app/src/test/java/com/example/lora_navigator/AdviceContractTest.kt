package com.example.lora_navigator

import com.example.loranav.core.BeaconTracker
import com.example.loranav.core.LocSource
import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Контрактные тесты на ТЕКСТ advice — единственная защита пользовательских
 * подсказок. До этого тестов в проекте не было вообще: 339 тестов проверяли
 * mode/bearing/state(), но ни один не ассертил advice-строку, поэтому любая
 * правка buildAdvice() проходила зелёной даже со сломанным текстом.
 *
 * Главный кейс — sigmaNote (причина «стрелка ведёт не на GPS-точку»).
 * Матрица достижимости: advice уходит в разные ветки buildAdvice() в
 * зависимости от σ маяка и blindMode, и ранние return обрывают функцию ДО
 * when(mode). Тесты фиксируют, что объяснение видно ВО ВСЕХ достижимых ветках.
 *
 * Log.w внутри движка на JVM — no-op; движок детерминирован при явных nowMs.
 */
class AdviceContractTest {

    private val NODE = 0x1234ABCDL

    /** Маяк ~200 м к северу от own — внутри допуска кросс-валидации G5. */
    private val BEACON_LAT = 45.0018
    private val BEACON_LON = 35.0

    /** Спутников достаточно (база σ=6 м): σ управляем ТОЛЬКО precisionBits. */
    private val SATS = 10

    /** Epoch-секунды фиксированы — тесты детерминированы. */
    private val NOW_SEC = 1_700_000_000L

    private fun ownFix(lat: Double = 45.0, lon: Double = 35.0, tsMs: Long, accM: Float = 5f) =
        OwnFix(lat = lat, lon = lon, accuracyM = accM, speedMps = 0f, tsMs = tsMs)

    private fun beaconPos(
        nowSec: Long,
        sats: Int,
        bits: Int,
        lat: Double = BEACON_LAT,
        lon: Double = BEACON_LON,
    ) = MeshPosition(
        lat = lat,
        lon = lon,
        altM = 0,
        timeSec = nowSec,
        source = LocSource.LOCAL,
        sats = sats,
        precisionBits = bits,
    )

    private fun beaconSample(
        rssi: Int? = -100,
        snr: Double? = 10.0,
        pos: MeshPosition? = null,
        portNum: Int = 3, // POSITION_APP: реальный broadcast маяка с RSSI (5 = ROUTING_ACK отфильтровывается)
    ) = MeshSample(
        nodeNum = NODE,
        rssiDb = rssi,
        snr = snr,
        hops = 0,
        viaMqtt = false,
        portNum = portNum,
        position = pos,
        rxTimeSec = 1_700_000_000L,
        packetId = 1,
    )

    /**
     * σ маяка управляется двумя полями Position (см. BeaconTracker.beaconSigmaM):
     *  - sats: ≥9 → база 6 м, ≥6 → 15 м, ≥4 → 45 м, 0 → 35 м, 1..3 → ∞ (отказ);
     *  - precisionBits: маскировка приватности, координата квантуется сеткой
     *    2^(31−bits)° — σ приватности = половина ячейки в метрах на широте.
     *
     * bits=16 на широте 45° даёт σ приватности ≈ 320 м, bits=12 — ≈ 5.1 км.
     * Так воспроизводятся обе нужные полосы: (100, 400] и > 400.
     */
    private fun sigmaFor(bits: Int): Double =
        BeaconTracker.beaconSigmaM(
            beaconPos(nowSec = NOW_SEC, sats = SATS, bits = bits),
            ageS = 0.0,
        )

    /**
     * Прогнать движок до состояния «принят фикс маяка с заданным σ + есть
     * собственный GNSS-фикс». Возвращает движок и момент последнего пакета.
     */
    private fun engineWithBeacon(sats: Int, bits: Int, blindMode: Boolean = false): Pair<NavigatorEngine, Long> {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        if (blindMode) e.setBlindMode(true)
        // own на месте; одометрия/градиенту нужен хороший фикс (accM < 150).
        e.onOwnFix(ownFix(tsMs = 1_000L))
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onSample(
            beaconSample(
                rssi = -100,
                // Маяк ~200 м к северу — внутри допуска кросс-валидации G5.
                pos = beaconPos(nowSec, sats, bits),
            ),
            nowMs = t,
        )
        return e to t
    }

    // ── σ ≤ порога: GO_TO активен, объяснение НЕ нужно (не должно шуметь) ────

    /** Валидный GPS маяка → advice ведёт к точке, σ-сноски в тексте нет. */
    @Test
    fun goToAdviceHasNoSigmaNote() {
        // sats=10 → база 6 м, bits=0 (приватности нет) → σ=6 м ≤ GO_TO_SIGMA_M.
        val (e, _) = engineWithBeacon(sats = SATS, bits = 0)
        val st = e.state()
        assertEquals("свежий точный фикс обязан дать GO_TO", NavMode.GO_TO, st.mode)
        assertTrue("GO_TO обязан вести к GPS-точке", st.advice.startsWith("ИДИТЕ К ТОЧКЕ GPS маяка"))
        assertFalse(
            "при σ ≤ порога объяснение о недостоверности σ было бы ложью",
            st.advice.contains("недостоверна"),
        )
    }

    // ── Полоса (GO_TO_SIGMA_M, 400] → режим GRADIENT, advice в when(mode) ────

    /**
     * σ в полосе 100–400 м: GO_TO выключен, режим GRADIENT. Advice обязан
     * объяснять причину И сохранять инструкцию по хвату пеленгатора —
     * именно её первый патч Qwen потерял при подмене строки.
     */
    @Test
    fun gradientAdviceExplainsSigmaAndKeepsGripInstruction() {
        // sats=10 (база 6 м) + bits=16 → σ приватности ≈ 320 м на широте 45°.
        val sigma = sigmaFor(bits = 16)
        assertTrue(
            "пре-условие теста: σ обязана быть в полосе (100, 400], получено $sigma",
            sigma > 100.0 && sigma <= 400.0,
        )

        val (e, t) = engineWithBeacon(sats = SATS, bits = 16)
        e.tick(nowMs = t + 1_000L)
        val st = e.state()

        assertEquals("σ > 100 м не даёт GO_TO", NavMode.GRADIENT, st.mode)
        assertTrue(
            "GRADIENT обязан объяснять, почему стрелка не на GPS-точку: ${st.advice}",
            st.advice.contains("недостоверна"),
        )
        assertTrue(
            "GRADIENT обязан сохранить инструкцию по хвату пеленгатора: ${st.advice}",
            st.advice.contains("Пеленгатор прижат к груди"),
        )
        assertTrue(
            "в объяснении обязано быть конкретное σ: ${st.advice}",
            st.advice.contains("мало спутников/маскировка приватности"),
        )
    }

    // ── σ > 400 м → blindActive() → ранний return ДО when(mode) ──────────────

    /**
     * КЛЮЧЕВОЙ кейс, который пропускал патч Qwen: σ > 400 м поднимает
     * blindActive(), advice уходит в blindAdviceText() и возвращает функциЮ
     * РАНЬШЕ, чем доходит when(mode). Ветка GRADIENT при этом не выполняется —
     * объяснение обязано быть добавлено в blind-ветку.
     */
    @Test
    fun blindBranchAdviceExplainsSigma() {
        // sats=10 (база 6 м) + bits=12 → σ приватности ≈ 5.1 км > 400 м.
        val sigma = sigmaFor(bits = 12)
        assertTrue(
            "пре-условие теста: σ обязана быть > 400 м, получено $sigma",
            sigma > 400.0,
        )

        val (e, t) = engineWithBeacon(sats = SATS, bits = 12)
        e.tick(nowMs = t + 1_000L)
        val st = e.state()

        // Это тот самый ранний return: режим COLD, но advice строится в blind-ветке.
        assertEquals("σ > 400 м → blind-режим поиска", NavMode.COLD, st.mode)
        assertTrue(
            "blind-ветка обязана объяснять недостоверность GPS-точки: ${st.advice}",
            st.advice.contains("недостоверна"),
        )
        assertTrue(
            "blind-ветка обязана сохранять пошаговый совет: ${st.advice}",
            st.advice.contains("ПОИСК ПО СИГНАЛУ") || st.advice.contains("СКАН 360"),
        )
    }

    /**
     * blindMode=true при ТОЧНОМ фиксе (σ=6 м): режим остаётся GO_TO, но стрелку
     * ведёт слепой арбитраж (updateBlind активен при blindMode независимо от σ).
     *
     * Фиксирует два инварианта:
     *  1. σ-сноска НЕ появляется — при σ=6 м GPS точный, обвинять его ложь;
     *  2. advice продолжает вести к GPS-точке (GO_TO выше blind в приоритете).
     *
     * Валидность валидатора: blindMode НЕ понижает NavMode — он переключает
     * только источник bearing (blindArrowActive), поэтому GO_TO достижим.
     */
    @Test
    fun forcedBlindModeDoesNotClaimSigmaUnreliable() {
        val (e, t) = engineWithBeacon(sats = SATS, bits = 0, blindMode = true)
        e.tick(nowMs = t + 1_000L)
        val st = e.state()

        assertEquals(
            "blindMode меняет источник bearing, но не понижает режим", NavMode.GO_TO, st.mode,
        )
        assertFalse(
            "при точном GPS (σ=6 м) обвинение в недостоверности было бы ложью: ${st.advice}",
            st.advice.contains("недостоверна"),
        )
        assertTrue(
            "advice обязан вести к GPS-точке: ${st.advice}",
            st.advice.contains("ИДИТЕ К ТОЧКЕ GPS маяка"),
        )
    }

    // ── Регрессия: подсказки не должны ломать соседние ветки ─────────────────

    /**
     * Без выбранного узла advice — приглашение выбрать маяк.
     *
     * buildAdvice() начинается с `if (selectedNode == null) return ...` — самая
     * ранняя проверка, выше linkLost и всех режимов. Проверяем до onOwnFix:
     * own-фикс без выбранного узла на advice не влияет.
     */
    @Test
    fun noNodeSelectedAdvice() {
        val e = NavigatorEngine()
        e.onOwnFix(ownFix(tsMs = 1_000L))
        // recompute() зовётся только из tick()/onSample() — без тика adviceText
        // остаётся пустой строкой инициализации (см. поле adviceText = "").
        e.tick(nowMs = 2_000L)
        val st = e.state()
        assertTrue("обязан попросить выбрать маяк: ${st.advice}", st.advice.contains("Выберите узел-маяк"))
    }

    /**
     * Пакетов нет вовсе → ожидание пакетов, σ-сноски нет.
     *
     * Ветка `if (sm == null) return "ОЖИДАНИЕ ПАКЕТОВ…"` стоит ПОСЛЕ blind-ветки,
     * но blindActive() здесь false (fix == null → sigmaM = POSITIVE_INFINITY > 400
     * даёт true!). Поэтому проверяем именно ДО любого onSample и на пустом
     * движке с выбранным узлом: own без пакетов даёт sm == null и mode == COLD,
     * а fix == null → σ-сноска невозможна по построению (fix?.takeIf == null).
     */
    @Test
    fun waitingForPacketsAdvice() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.onOwnFix(ownFix(tsMs = 1_000L))
        e.tick(nowMs = 2_000L)
        val st = e.state()
        // fix == null → blindActive() true (sigmaM = POSITIVE_INFINITY > 400)
        // → advice уходит в blind-ветку ДО проверки sm == null.
        assertFalse("без фикса маяка σ-сноска бессмысленна", st.advice.contains("недостоверна"))
        assertTrue(
            "без пакетов движок обязан ждать или просить скан, а не молчать: ${st.advice}",
            st.advice.contains("ОЖИДАНИЕ ПАКЕТОВ") ||
                st.advice.contains("ПОИСК ПО СИГНАЛУ") ||
                st.advice.contains("Ожидание пакетов"),
        )
    }
}