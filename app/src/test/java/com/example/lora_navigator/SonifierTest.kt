package com.example.lora_navigator

import com.example.loranav.core.NavMode
import com.example.loranav.core.RssiCalibration
import com.example.loranav.core.Sonifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T3.3.3 «Сонификация + wake-lock» — юнит-тесты ЧИСТОЙ логики core/Sonifier
 * (без Android): маппинг S→частота, клампы, нормировка, выбор паттернов.
 *
 * Порядок аргументов patternFor: (mode, sDb, scanRunning, binsFilled, binsTotal).
 */
class SonifierTest {

    // ── Маппинг S → частота ───────────────────────────────────────────────────

    /**
     * Монотонность: более сильный S (ближе к насыщению) → частота не ниже.
     * Полевое требование ТЗ: «приближение = тон выше».
     */
    @Test
    fun frequencyMonotonicWithSignal() {
        var prev = Sonifier.frequencyHz(-120.0)
        var s = -119.0
        while (s <= Sonifier.TOP_DBM) {
            val hz = Sonifier.frequencyHz(s)
            assertTrue(
                "частота должна не убывать: S=$s, prev=$prev, cur=$hz",
                hz >= prev,
            )
            prev = hz
            s += 1.0
        }
        // Строгий рост хотя бы на всём диапазоне: худший ≠ лучший.
        assertTrue(
            "S=−40 должен звучать выше S=−120",
            Sonifier.frequencyHz(Sonifier.TOP_DBM) > Sonifier.frequencyHz(Sonifier.BOTTOM_DBM),
        )
    }

    /**
     * Клампы: S выше верха (насыщение, −10 дБм) и ниже низа (шум, −140 дБм)
     * не выбрасывают исключений и держат частоту в границах диапазона.
     */
    @Test
    fun frequencyClampedOutsideRange() {
        val above = Sonifier.frequencyHz(-10.0) // далеко за насыщением
        assertTrue(above in Sonifier.MIN_HZ..Sonifier.MAX_HZ)
        assertEquals(Sonifier.MAX_HZ, above)
        val below = Sonifier.frequencyHz(-140.0) // ниже шумового пола
        assertTrue(below in Sonifier.MIN_HZ..Sonifier.MAX_HZ)
        assertEquals(Sonifier.MIN_HZ, below)
    }

    /** Частоты границ диапазона ровно на границах нормировки. */
    @Test
    fun frequencyAtBounds() {
        assertEquals(Sonifier.MIN_HZ, Sonifier.frequencyHz(Sonifier.BOTTOM_DBM))
        assertEquals(Sonifier.MAX_HZ, Sonifier.frequencyHz(Sonifier.TOP_DBM))
    }

    // ── Нормировка ────────────────────────────────────────────────────────────

    /** normalize уважает границы проекта: 0.0 при худшем, 1.0 при лучшем. */
    @Test
    fun normalizeRespectsProjectBounds() {
        assertEquals(0.0, Sonifier.normalize(Sonifier.BOTTOM_DBM), 1e-9)
        assertEquals(1.0, Sonifier.normalize(Sonifier.TOP_DBM), 1e-9)
        assertEquals(0.0, Sonifier.normalize(-150.0), 1e-9)  // кламп снизу
        assertEquals(1.0, Sonifier.normalize(-25.0), 1e-9)   // кламп сверху
        // Середина диапазона: (−80 − (−120)) / 80 = 0.5.
        assertEquals(0.5, Sonifier.normalize(-80.0), 1e-9)
    }

    // ── Выбор паттерна ────────────────────────────────────────────────────────

    /** Нет маяка (mode == null) → молчание (repeats = 0). */
    @Test
    fun noBeaconSelectedIsSilent() {
        val p = Sonifier.patternFor(null, -70.0, false, 0, 8)
        assertEquals(0, p.repeats)
        assertFalse(p.vibrate)
    }

    /** Нет уровня сигнала (sDb == null) → паттерн «линк молчит» без частоты. */
    @Test
    fun noSignalPattern() {
        val p = Sonifier.patternFor(NavMode.COLD, null, false, 0, 8)
        assertEquals(1, p.repeats)
        assertEquals(Sonifier.NO_SIGNAL_INTERVAL_MS, p.intervalMs)
        // Молчаливый паттерн: редкий одиночный гудок, без вибро.
        assertFalse(p.vibrate)
    }

    /** Идёт добор скана (бины не добраны, дальняя зона) → «доберите сектор». */
    @Test
    fun scanTopupPattern() {
        val p = Sonifier.patternFor(NavMode.COLD, -90.0, true, 2, 8)
        assertEquals(Sonifier.TOPUP_INTERVAL_MS, p.intervalMs)
        assertTrue("добор скана — серия пульсаций", p.repeats >= 2)
        assertTrue("пульс дублируется вибро (телефон на груди)", p.vibrate)
    }

    /**
     * Доборный паттерн НЕ выбирается, когда все бины прогона заполнены
     * (8/8): во время RUNNING движок подсказывает добор до полного круга
     * (Scan360.buildPrompt → targetDeg), поэтому порог «добрано» = binsTotal.
     */
    @Test
    fun scanDoneGoesToTracking() {
        val p = Sonifier.patternFor(NavMode.GO_TO, -90.0, true, 8, 8)
        assertEquals("полный круг — уже не «доберите сектор»", Sonifier.TRACK_INTERVAL_MS, p.intervalMs)
        assertEquals("треккинг — непрерывный тон", 0, p.repeats)
    }

    /** Ближняя зона (S ≥ CLOSE_DBM) → «цель рядом»: частый, учащённый паттерн. */
    @Test
    fun targetNearPatternInCloseZone() {
        val p = Sonifier.patternFor(NavMode.CLOSE, -50.0, false, 0, 8)
        assertEquals(Sonifier.TARGET_NEAR_INTERVAL_MS, p.intervalMs)
        assertTrue("«цель рядом» — серия трелей", p.repeats >= 2)
        assertTrue(p.vibrate)
        // Учащённый относительно добора: интервал короче.
        assertTrue(p.intervalMs < Sonifier.TOPUP_INTERVAL_MS)
    }

    /** Режим FOUND тоже «цель рядом»: движок ставит FOUND только по
     *  сглаженному S в ближней зоне (SATURATION−5), так что вход согласован. */
    @Test
    fun foundModeIsTargetNear() {
        val p = Sonifier.patternFor(NavMode.FOUND, RssiCalibration.SATURATION_DBM - 1.0, false, 0, 8)
        assertEquals(Sonifier.TARGET_NEAR_INTERVAL_MS, p.intervalMs)
    }

    /** Обычное следование (GO_TO, сигнал средний, не ближняя зона) → треккинг. */
    @Test
    fun trackingPatternWhenFollowing() {
        val p = Sonifier.patternFor(NavMode.GO_TO, -85.0, false, 0, 8)
        assertEquals("треккинг — непрерывный тон", 0, p.repeats)
        assertEquals(Sonifier.TRACK_INTERVAL_MS, p.intervalMs)
        assertEquals(Sonifier.TRACK_DURATION_MS, p.durationMs)
    }

    /** Порог ближней зоны паттерна совпадает с CLOSE_DBM проекта. */
    @Test
    fun closeZoneThresholdMatchesProject() {
        val justBelow = Sonifier.patternFor(NavMode.GO_TO, RssiCalibration.CLOSE_DBM - 0.5, false, 0, 8)
        val justAbove = Sonifier.patternFor(NavMode.GO_TO, RssiCalibration.CLOSE_DBM + 0.5, false, 0, 8)
        assertEquals("ниже CLOSE_DBM — треккинг", 0, justBelow.repeats)
        assertEquals("выше CLOSE_DBM — «цель рядом»", 2, justAbove.repeats)
    }

    // ── stateKey (антидребезг для Android-слоя) ──────────────────────────────

    /** Дрейф S внутри одной 3-дБ ступени не меняет ключ — тон не дёргается. */
    @Test
    fun stateKeyStableWithinQuantum() {
        // −85.0 и −84.0 попадают в одну ступень (it/3): −29 у обеих (int-деление).
        val k1 = Sonifier.stateKey(NavMode.GO_TO, -85.0, false, 0, 8)
        val k2 = Sonifier.stateKey(NavMode.GO_TO, -84.0, false, 0, 8)
        assertEquals(k1, k2)
    }

    /** Смена режима всегда меняет ключ. */
    @Test
    fun stateKeyChangesWithMode() {
        val a = Sonifier.stateKey(NavMode.GO_TO, -85.0, false, 0, 8)
        val b = Sonifier.stateKey(NavMode.GO_TO, -85.0, false, 0, 8)
        assertEquals(a, b)
        val c = Sonifier.stateKey(NavMode.FOUND, -85.0, false, 0, 8)
        assertFalse(a, a == c)
    }
}