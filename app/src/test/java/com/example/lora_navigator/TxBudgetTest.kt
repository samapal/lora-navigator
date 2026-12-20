package com.example.lora_navigator

import com.example.loranav.mesh.TxBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T2.1: бюджет TX и условия ускорения пинга (чистая математика, без Android).
 *
 * Сценарии приёмки:
 *  - лимит 1% → ускорения нет (всегда 12 с);
 *  - бюджет превышен → ускорения нет;
 *  - EU_868 + пустой бюджет → ускорение разрешено;
 *  - не-EU_868 диапазон → ускорения нет.
 */
class TxBudgetTest {

    /** LongFast, payload 16 байт: airtime ≈ 108.5 мс (AN1200.13: SER=1, nSymbol≈13.25). */
    private val airtime = TxBudget.airtimeMs(TxBudget.PING_RESPONSE_PAYLOAD_BYTES, TxBudget.LONG_FAST)

    @Test
    fun airtimeLongFastInPlausibleRange() {
        // AN1200.13 SF11/250 кГц CR4/5, 16 байт: SER = ceil((128−44+22)/3276.8) = 1,
        // nSymbol = 4.25 + 8 + 1 = 13.25; Tsym = 2048 мкс; airtime ≈ 13.25·2048/250000·1000…
        // → 108.5 мс. Рамка «пакет ≪ 1 с» — 50–200 мс.
        assertTrue("airtime=$airtime мс должен быть 50–200 мс", airtime in 50.0..200.0)
    }

    @Test
    fun dutyCycleOnePercentNeverSpeedsUp() {
        val b = TxBudget.Budget()
        assertFalse(
            "лимит 1% — ускорение запрещено независимо от бюджета",
            TxBudget.canSpeedUpPing(
                freqStartMhz = 869.4, freqEndMhz = 869.65,
                dutyCycleLimitPct = 1.0,
                budget = b, airtimeMs = airtime,
                fastPeriodMs = 8_000L, nowMs = 0L,
            ),
        )
    }

    @Test
    fun budgetExceededBlocksSpeedUp() {
        val b = TxBudget.Budget()
        // Заряжаем бюджет远超 лимита: 10% часа = 360 000 мс; 0.8·360 000 = 288 000 мс.
        b.addTx(0L, 290_000.0)
        assertFalse(
            "бюджет превышен — ускорения нет",
            TxBudget.canSpeedUpPing(
                freqStartMhz = 869.4, freqEndMhz = 869.65,
                dutyCycleLimitPct = 10.0,
                budget = b, airtimeMs = airtime,
                fastPeriodMs = 8_000L, nowMs = 1_000L,
            ),
        )
    }

    @Test
    fun eu868EmptyBudgetAllowsSpeedUp() {
        val b = TxBudget.Budget()
        assertTrue(
            "EU_868 + пустой бюджет — ускорение разрешено",
            TxBudget.canSpeedUpPing(
                freqStartMhz = 869.4, freqEndMhz = 869.65,
                dutyCycleLimitPct = 10.0,
                budget = b, airtimeMs = airtime,
                fastPeriodMs = 8_000L, nowMs = 0L,
            ),
        )
    }

    @Test
    fun nonEu868BandNeverSpeedsUp() {
        val b = TxBudget.Budget()
        assertFalse(
            "US 902–928 (100% duty, но не EU_868) — по правилу ТЗ ускорения нет",
            TxBudget.canSpeedUpPing(
                freqStartMhz = 902.0, freqEndMhz = 928.0,
                dutyCycleLimitPct = 100.0,
                budget = b, airtimeMs = airtime,
                fastPeriodMs = 8_000L, nowMs = 0L,
            ),
        )
        assertFalse(
            "EU_866 (2.5% duty) — ускорения нет",
            TxBudget.canSpeedUpPing(
                freqStartMhz = 865.6, freqEndMhz = 867.6,
                dutyCycleLimitPct = 2.5,
                budget = b, airtimeMs = airtime,
                fastPeriodMs = 8_000L, nowMs = 0L,
            ),
        )
    }

    @Test
    fun budgetWindowPrunesOldTx() {
        val b = TxBudget.Budget()
        // Передача «час назад» вне окна: не должна учитываться сейчас.
        b.addTx(0L, 300_000.0)
        assertEquals(0.0, b.usedMs(TxBudget.BUDGET_WINDOW_MS + 1), 1e-9)
    }
}