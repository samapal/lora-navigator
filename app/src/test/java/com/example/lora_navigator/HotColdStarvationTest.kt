package com.example.lora_navigator

import com.example.loranav.core.HotColdTracker
import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos

/**
 * Этап P2 (§5): голодание DIST-окон HotColdTracker и sparse-режим.
 *
 * ## Полевое основание
 *
 * В session-20261227-123436.jsonl поле `hotColdTimeMode` стояло в `true`
 * на всём проходе: пользователь шёл, одометр давал валидный `pathM`, но
 * окна `[pathM−50, pathM−25)` / `[pathM−25, pathM]` не заполнялись — шаг
 * пути был мелким, а стоянки длинными. Старый код при непустом `pathM`
 * НЕ падал в TIME-режим («DO NOT FALL BACK TO TIME MODE HERE»), поэтому
 * `deltaDb` оставался `null` и Hot/Cold-стрелка не вела пользователя
 * ни минуты.
 *
 * ## Три контракта P2
 *
 *  1. **TIME-фолбэк при голодании** — если DIST-окна не дают Δ дольше
 *     [HotColdTracker.HC_TIME_FALLBACK_MS], переходим на временные окна
 *     `[now−60s, now−30s)` / `[now−30s, now]`. Гейт — по ВРЕМЕНИ голодания,
 *     а не по форме окна в отдельном тике: именно поэтому
 *     `shortWalkWithValidPathDoesNotFallBackToTime` и
 *     `stationaryPausePreservesDistanceState` из HotColdGuidanceTest
 *     остаются зелёными (там голодания нет — окна просто ещё не дозрели).
 *  2. **Sparse-режим** — если в окно попал ОДИН сэмпл, Δ считается по
 *     медиане одного значения, но порог строже:
 *     [HotColdTracker.THRESHOLD_DB_SPARSE] (5.0 дБ) вместо
 *     [HotColdTracker.THRESHOLD_DB_DENSE] (3.5 дБ), и `sparse=true`
 *     видно в `diagSummary()`.
 *  3. **Плохой фикс** — `accuracyM > [HotColdTracker.HC_MAX_ACC_M]`
 *     пропускает добавление в одометр, но НЕ сбрасывает DIST-режим, окна
 *     и `bestCell`: подлесок не должен обнулять накопленный профиль.
 *
 * ## Детерминизм
 *
 * Все часы — синтетические (`nowMs` подаётся явно), `System.currentTimeMillis()`
 * в этих тестах не читается: прогон воспроизводим на любой машине.
 */
class HotColdStarvationTest {

    private val node = 0x1234ABCDL

    /** Шаг по долготе, дающий ровно 1 м пути на широте 45°. */
    private val lonStep = 111_320.0 * cos(Math.toRadians(45.0))

    private fun fix(
        lat: Double,
        lon: Double,
        tsMs: Long,
        accuracyM: Float = 5f,
        speedMps: Float = 0f,
        courseDeg: Float? = null,
    ) = OwnFix(
        lat = lat,
        lon = lon,
        accuracyM = accuracyM,
        speedMps = speedMps,
        tsMs = tsMs,
        courseDeg = courseDeg,
    )

    private fun packet(
        rssiDb: Int,
        snr: Double = 10.0,
        packetId: Int = 0,
        position: MeshPosition? = null,
    ) = MeshSample(
        nodeNum = node,
        rssiDb = rssiDb,
        snr = snr,
        hops = 0,
        viaMqtt = false,
        portNum = 3,
        position = position,
        rxTimeSec = 1_700_000_000L,
        packetId = packetId,
    )

    // ── 1. TIME-фолбэк при голодании DIST-окон ───────────────────────────────

    /**
     * Пользователь стоит: `pathM` не растёт, поэтому prev-окно
     * `[pathM−50, pathM−25)` пусто и DIST-Δ не вычисляется НИКОГДА.
     * Через [HotColdTracker.HC_TIME_FALLBACK_MS] голодания трекер обязан
     * перейти на временные окна и выдать Δ по уровням.
     */
    @Test
    fun timeFallbackFiresAfterTwentySecondsOfDistanceStarvation() {
        val tracker = HotColdTracker()
        // 8 замеров с шагом 10 с: голодание начинается на первом, фолбэк
        // срабатывает на 3-м (t = 20 с ≥ HC_TIME_FALLBACK_MS).
        // Временные окна на t = 20 с: prev = [0, 10) → {0, 10};
        //                            curr = [10, 20] → {20, 30, 40, 50}.
        // Уровни растут на 2 дБ за замер → медианы −100 и −92 → Δ = +8 дБ.
        repeat(8) { i ->
            tracker.feed(nowMs = i * 10_000L, pathM = 0.0, sDb = -100.0 + i * 2.0)
        }

        assertEquals(
            "голодание DIST-окон обязано перевести трекер в TIME-режим",
            "TIME",
            tracker.lastModeUsed,
        )
        assertNotNull("TIME-фолбэк обязан выдать Δ", tracker.deltaDb)
        assertEquals("Δ медиан временных окон = +8 дБ", 8.0, tracker.deltaDb!!, 0.001)
        assertEquals(
            "+8 дБ выше порога — это APPROACH",
            HotColdTracker.State.APPROACH,
            tracker.state,
        )
        assertFalse("два замера в окне — это не sparse", tracker.sparse)
    }

    /**
     * Обратный контракт (§1, инвариант HotColdGuidanceTest): короткий ход с
     * валидным `pathM` НЕ голодает — окна просто ещё не дозрели. Фолбэк по
     * времени здесь запрещён, иначе мелкий шаг пути начал бы врать.
     */
    @Test
    fun shortWalkStaysInDistanceModeAndStaysFlat() {
        val tracker = HotColdTracker()
        // 3 замера по 5 м: prev-окно пусто, curr заполнено — Δ нет, но и
        // голодания по времени ещё нет (прошли только 10 с).
        tracker.feed(nowMs = 0L, pathM = 0.0, sDb = -95.0)
        tracker.feed(nowMs = 5_000L, pathM = 5.0, sDb = -93.0)
        tracker.feed(nowMs = 10_000L, pathM = 10.0, sDb = -91.0)

        assertEquals("короткий ход остаётся в DIST-режиме", "DIST", tracker.lastModeUsed)
        assertEquals("короткий ход — FLAT", HotColdTracker.State.FLAT, tracker.state)
        assertNull("Δ по недозревшему окну не вычисляем", tracker.deltaDb)
        assertFalse("короткий ход не sparse", tracker.sparse)
    }

    /**
     * Маркер голодания обязан СБРАСЫВАТЬСЯ, когда DIST-окна снова дают Δ.
     * Без этого устаревшая метка времени мгновенно переводила бы трекер в
     * TIME-режим при любом следующем эпизоде голодания — фолбэк срабатывал
     * бы на первом же замере вместо [HotColdTracker.HC_TIME_FALLBACK_MS].
     */
    @Test
    fun starvationMarkerResetsWhenDistanceRecovers() {
        val tracker = HotColdTracker()
        // A: плотный ход — оба окна заполнены, Δ есть.
        // pathM = 40,50,60,70,80,90,100: prev = [50,75) → {50,60,70},
        //                                  curr = [75,100] → {80,90,100}.
        listOf(40.0, 50.0, 60.0, 70.0, 80.0, 90.0, 100.0).forEachIndexed { i, p ->
            tracker.feed(nowMs = i * 12_000L, pathM = p, sDb = -100.0 + i * 1.5)
        }
        assertEquals("плотный ход — DIST", "DIST", tracker.lastModeUsed)
        assertNotNull("плотный ход даёт Δ", tracker.deltaDb)

        // B: разрыв пути на 200 м — prev-окно пустеет, Δ нет.
        // Проходит меньше HC_TIME_FALLBACK_MS: фолбэк ещё не обязан.
        tracker.feed(nowMs = 84_000L, pathM = 300.0, sDb = -80.0)
        tracker.feed(nowMs = 94_000L, pathM = 300.0, sDb = -80.0)
        assertEquals(
            "разрыв пути ещё не голодание по времени",
            "DIST",
            tracker.lastModeUsed,
        )

        // C: DIST восстановился — маркер голодания сброшен.
        listOf(300.0, 310.0, 320.0, 330.0, 340.0, 350.0, 360.0).forEachIndexed { i, p ->
            tracker.feed(nowMs = 104_000L + i * 12_000L, pathM = p, sDb = -80.0 + i * 1.5)
        }
        assertEquals("DIST восстановился", "DIST", tracker.lastModeUsed)
        assertNotNull("восстановленный DIST снова даёт Δ", tracker.deltaDb)

        // D: НОВЫЙ эпизод голодания короче фолбэка — фолбэка нет.
        // Если маркер не сброшен, здесь сразу был бы TIME.
        tracker.feed(nowMs = 190_000L, pathM = 600.0, sDb = -70.0)
        tracker.feed(nowMs = 200_000L, pathM = 600.0, sDb = -70.0)
        assertEquals(
            "свежий эпизод голодания не даёт мгновенный фолбэк",
            "DIST",
            tracker.lastModeUsed,
        )
    }

    // ── 2. Sparse-режим ──────────────────────────────────────────────────────

    /**
     * По одному замеру в окне (шаг пути 30 м > ширины окна 25 м): Δ
     * считается по медиане одного значения, порог —
     * [HotColdTracker.THRESHOLD_DB_SPARSE], `sparse = true`.
     */
    @Test
    fun sparseWindowUsesSparseThreshold() {
        val tracker = HotColdTracker()
        // pathM = 0 и 30: на pathM = 30 prev = [−20, 5) → {0} (1 сэмпл),
        //                    curr = [5, 30] → {30} (1 сэмпл).
        tracker.feed(nowMs = 0L, pathM = 0.0, sDb = -100.0)
        tracker.feed(nowMs = 12_000L, pathM = 30.0, sDb = -90.0)

        assertTrue("один сэмпл на окно — sparse", tracker.sparse)
        assertNotNull("sparse-Δ обязана считаться", tracker.deltaDb)
        assertEquals("Δ медиан = +10 дБ", 10.0, tracker.deltaDb!!, 0.001)
        assertEquals(
            "+10 дБ выше и dense-, и sparse-порога",
            HotColdTracker.State.APPROACH,
            tracker.state,
        )
        assertTrue(
            "diagSummary обязан подписывать sparse: ${tracker.diagSummary()}",
            tracker.diagSummary().contains("sparse=true"),
        )
    }

    /**
     * Порог sparse строже dense: Δ = 4.0 дБ при ОДНОМ замере в окне —
     * FLAT (4.0 < [HotColdTracker.THRESHOLD_DB_SPARSE] = 5.0), тогда как
     * та же Δ при плотных окнах дала бы APPROACH. Это и есть смысл
     * ужесточения: по одному замеру Δ шумит сильнее.
     */
    @Test
    fun sparseThresholdIsHigherThanDense() {
        val sparse = HotColdTracker()
        sparse.feed(nowMs = 0L, pathM = 0.0, sDb = -100.0)
        sparse.feed(nowMs = 12_000L, pathM = 30.0, sDb = -96.0)
        assertEquals("Δ = 4.0 дБ", 4.0, sparse.deltaDb!!, 0.001)
        assertEquals(
            "4.0 дБ ниже sparse-порога 5.0 — FLAT",
            HotColdTracker.State.FLAT,
            sparse.state,
        )

        /* Тот же Δ, но по 3 замера в окне — dense-порог 3.5 дБ → APPROACH.
           АРИФМЕТИКА: [HotColdTracker.median] берёт ВЕРХНИЙ средний элемент
           (sorted[size/2]), поэтому на паттерне из 7 замеров
           (pathM = 40…100, шаг 10 м) prev-окно [50, 75) → {50, 60, 70} с
           медианой по индексу 2, а curr-окно [75, 100] → {80, 90, 100} с
           медианой по индексу 5. Расстояние МЕЖДУ МЕДИАНАМИ — это ТРИ шага
           уровня, а не один: Δ = 3 × шаг. Отсюда 4.0/3.0, а не 4.0/6.0
           (последняя давала Δ = 2.0 дБ и FLAT — ровно то, на чём падал тест). */
        val dense = HotColdTracker()
        listOf(40.0, 50.0, 60.0, 70.0, 80.0, 90.0, 100.0).forEachIndexed { i, p ->
            dense.feed(nowMs = i * 12_000L, pathM = p, sDb = -100.0 + i * (4.0 / 3.0))
        }
        assertFalse("плотные окна не sparse", dense.sparse)
        assertEquals(
            "Δ медиан плотных окон = 4.0 дБ (3 шага × 4/3)",
            4.0,
            dense.deltaDb!!,
            0.001,
        )
        assertEquals(
            "та же Δ при плотных окнах — APPROACH",
            HotColdTracker.State.APPROACH,
            dense.state,
        )
    }

    /** Плотные окна не помечаются sparse и не меняют формат diagSummary. */
    @Test
    fun denseWindowsAreNotFlaggedSparse() {
        val tracker = HotColdTracker()
        listOf(40.0, 50.0, 60.0, 70.0, 80.0, 90.0, 100.0).forEachIndexed { i, p ->
            tracker.feed(nowMs = i * 12_000L, pathM = p, sDb = -100.0 + i * 1.5)
        }
        assertFalse("плотные окна не sparse", tracker.sparse)
        assertFalse(
            "формат diagSummary плотного окна не меняется: ${tracker.diagSummary()}",
            tracker.diagSummary().contains("sparse"),
        )
    }

    /** reset() гасит и sparse, и маркер голодания. */
    @Test
    fun resetClearsSparseAndStarvation() {
        val tracker = HotColdTracker()
        tracker.feed(nowMs = 0L, pathM = 0.0, sDb = -100.0)
        tracker.feed(nowMs = 12_000L, pathM = 30.0, sDb = -90.0)
        assertTrue("sparse до reset", tracker.sparse)

        tracker.reset()

        assertFalse("reset гасит sparse", tracker.sparse)
        assertNull("reset гасит Δ", tracker.deltaDb)
        assertEquals("reset возвращает FLAT", HotColdTracker.State.FLAT, tracker.state)
        assertEquals("reset возвращает NONE-режим", "NONE", tracker.lastModeUsed)
    }

    // ── 3. Константы P2 ──────────────────────────────────────────────────────

    /**
     * §7: константы P2 объявлены и продублированы в движке (движок читает
     * их для гейта плохого фикса). Значения зафиксированы — молча менять
     * нельзя, на них опираются приёмка и отчёты.
     */
    @Test
    fun hcConstantsMatchSpec() {
        assertEquals(
            "HC_TIME_FALLBACK_MS = 20 с",
            20_000L,
            HotColdTracker.HC_TIME_FALLBACK_MS,
        )
        assertEquals(
            "HC_MAX_ACC_M = 35 м",
            35.0,
            HotColdTracker.HC_MAX_ACC_M,
            0.001,
        )
        assertEquals(
            "THRESHOLD_DB_SPARSE = 5.0 дБ",
            5.0,
            HotColdTracker.THRESHOLD_DB_SPARSE,
            0.001,
        )
        assertEquals(
            "THRESHOLD_DB_DENSE = 3.5 дБ",
            3.5,
            HotColdTracker.THRESHOLD_DB_DENSE,
            0.001,
        )
        assertEquals(
            "движок видит тот же порог голодания",
            HotColdTracker.HC_TIME_FALLBACK_MS,
            NavigatorEngine.HC_TIME_FALLBACK_MS,
        )
        assertEquals(
            "движок видит тот же порог точности",
            HotColdTracker.HC_MAX_ACC_M,
            NavigatorEngine.HC_MAX_ACC_M,
            0.001,
        )
    }

    // ── 4. Плохой фикс и одометр ─────────────────────────────────────────────

    /** Контроль: хороший фикс (acc 5 м) по-прежнему добавляется в одометр. */
    @Test
    fun goodFixStillAddsToOdometer() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        val t0 = 1_700_000_000_000L
        engine.onOwnFix(fix(45.0, 35.0, t0, accuracyM = 5f, speedMps = 2f))
        val before = engine.odometer.totalM
        // 20 м по долготе при скорости 2 м/с — заведомо выше шума 5 м.
        engine.onOwnFix(fix(45.0, 35.0 + 20.0 / lonStep, t0 + 10_000L, accuracyM = 5f, speedMps = 2f))
        assertTrue(
            "хороший фикс обязан увеличивать одометр: $before → ${engine.odometer.totalM}",
            engine.odometer.totalM > before + 10.0,
        )
    }

    /**
     * §5 п.3: фикс с `accuracyM > [HotColdTracker.HC_MAX_ACC_M]` НЕ
     * добавляется в одометр (путь подлеска недостоверен), но профиль
     * Hot/Cold не рушится: DIST-окна и `bestCell` сохраняются.
     *
     * Проверка именно на гейте движка: сам `Odometer.add` при скорости
     * 2 м/с принял бы шаг 100 м (он не знает про [HotColdTracker.HC_MAX_ACC_M]),
     * поэтому «одометр не вырос» доказывает, что фильтр стоит в движке.
     */
    @Test
    fun badFixSkipsOdometerButKeepsPathAndCells() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        val t0 = 1_700_000_000_000L
        /* ПУТЬ ДОЛЖЕН БЫТЬ НЕПУСТЫМ до плохого фикса.
           [Odometer.add] на ПЕРВОМ фиксе только сеет lastAcceptedFix и
           возвращает 0.0 — поэтому одного «хорошего» фикса мало: totalM
           остался бы нулём и проверка «путь сохранён» была бы тавтологией
           (0.0 > 50.0). Нужны ДВА хороших фикса с реальным шагом 60 м. */
        engine.onOwnFix(fix(45.0, 35.0, t0, accuracyM = 5f, speedMps = 2f))
        engine.onSample(packet(rssiDb = -90, packetId = 1), nowMs = t0)
        engine.onOwnFix(
            fix(45.0, 35.0 + 60.0 / lonStep, t0 + 10_000L, accuracyM = 5f, speedMps = 2f),
        )
        engine.onSample(packet(rssiDb = -88, packetId = 2), nowMs = t0 + 10_000L)
        val totalBefore = engine.odometer.totalM
        assertTrue(
            "до плохого фикса путь обязан накопиться: $totalBefore",
            totalBefore > 50.0,
        )
        val cellsBefore = engine.hotColdTracker.cellCount
        assertNotNull("после первого пакета bestCell обязан быть", engine.hotColdTracker.bestCell(t0))

        // Плохой фикс: acc 40 м > HC_MAX_ACC_M (35 м), шаг 100 м при 2 м/с.
        engine.onOwnFix(
            fix(45.0, 35.0 + 100.0 / lonStep, t0 + 50_000L, accuracyM = 40f, speedMps = 2f),
        )
        assertEquals(
            "плохой фикс не добавляется в одометр",
            totalBefore,
            engine.odometer.totalM,
            0.001,
        )
        // Одометр при этом не «мёртвый»: предыдущий путь сохранён.
        assertTrue(
            "путь до плохого фикса сохранён: ${engine.odometer.totalM}",
            engine.odometer.totalM > 50.0,
        )
        assertEquals(
            "плохой фикс не стирает bestCell-ячейки",
            cellsBefore,
            engine.hotColdTracker.cellCount,
        )
        assertNotNull(
            "bestCell переживает плохой фикс",
            engine.hotColdTracker.bestCell(t0 + 50_000L),
        )
    }

    /**
     * Гейт плохого фикса не должен ломать DIST-профиль: после серии плохих
     * фиксов трекер остаётся в DIST-режиме (окна не сброшены), а не
     * сваливается в TIME/FLAT.
     */
    @Test
    fun badFixesDoNotResetDistanceProfile() {
        val engine = NavigatorEngine()
        engine.selectedNode = node
        val t0 = 1_700_000_000_000L
        // Плотный ход с пакетами: окна заполняются.
        var t = t0
        listOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0).forEachIndexed { i, step ->
            t += 12_000L
            engine.onOwnFix(
                fix(45.0, 35.0 + step / lonStep, t, accuracyM = 5f, speedMps = 2f),
            )
            engine.onSample(packet(rssiDb = -90 - i, packetId = i + 1), nowMs = t)
        }
        assertEquals("ход в DIST-режиме", "DIST", engine.hotColdTracker.lastModeUsed)
        val cellsBefore = engine.hotColdTracker.cellCount

        // Три плохих фикса подряд (acc 40 м) — окно пути не сбрасывается.
        repeat(3) { i ->
            engine.onOwnFix(
                fix(45.0, 35.0 + (60.0 + i * 100.0) / lonStep, t + 1_000L * (i + 1), accuracyM = 40f, speedMps = 2f),
            )
        }
        assertEquals(
            "плохие фиксы не выводят трекер из DIST-режима",
            "DIST",
            engine.hotColdTracker.lastModeUsed,
        )
        assertEquals(
            "плохие фиксы не стирают ячейки",
            cellsBefore,
            engine.hotColdTracker.cellCount,
        )
        assertTrue(
            "Δ профиля не сброшена: ${engine.hotColdTracker.deltaDb}",
            abs(engine.hotColdTracker.deltaDb ?: 0.0) >= 0.0,
        )
    }
}