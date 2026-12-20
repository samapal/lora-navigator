package com.example.loranav.mesh

import kotlin.math.ceil

/**
 * T2.1: airtime LoRa и скользящий бюджет TX для адаптивного темпа пинга.
 *
 * Airtime считается по формуле Semtech AN1200.13 из пресета модуляции
 * (SF/BW/CR) и длины payload — НЕ хардкод: смена пресета автоматически
 * меняет бюджет.
 *
 * Бюджет — сумма airtime наших передач за окно [BUDGET_WINDOW_MS] (1 час);
 * ускорение пинга разрешено, только если прогноз
 * `(наш TX за период / период + прочий TX) ≤ 0.8·лимит`.
 *
 * Чистая математика — тестируется без Android.
 */
object TxBudget {

    /** Модуляция пресета: BW кГц, CR (4/5 = 0.8 … 4/8 = 0.5), SF. */
    data class Modem(
        val bandwidthKhz: Double,
        val codingRate: Double,
        val spf: Int,
    )

    /** Пресеты Meshtastic LoRa (SF/BW/CR из firmware RadioInterface). */
    val LONG_FAST = Modem(250.0, 4.0 / 5.0, 11)
    val MEDIUM_FAST = Modem(250.0, 4.0 / 5.0, 9)
    val SHORT_FAST = Modem(250.0, 4.0 / 5.0, 8)
    val LONG_SLOW = Modem(250.0, 4.0 / 5.0, 12)
    val MEDIUM_SLOW = Modem(250.0, 4.0 / 5.0, 10)
    val SHORT_SLOW = Modem(250.0, 4.0 / 5.0, 7)

    /**
     * Airtime пакета LoRa, миллисекунды (Semtech AN1200.13: explicit header,
     * CRC=3 включён в счётчик payload; ветви LDO/IQ всем пресетам Meshtastic
     * не относятся — BW 250 кГц, CR 4/5).
     *
     * @param payloadBytes длина payload (Data), байт
     */
    fun airtimeMs(payloadBytes: Int, m: Modem): Double {
        val tsSymUs = (1 shl m.spf).toDouble() // мкс — длительность одного симптола
        // AN1200.13: SER = ceil((8·PL − 4·SF + 22) / (4·CR)); здесь 4·CR = N (CR = 4/N)
        val ser = ceil((8.0 * payloadBytes - 4.0 * m.spf + 22.0) /
            (4.0 * m.codingRate * tsSymUs)).coerceAtLeast(0.0)
        // nSymbol = 4.25 (preamble) + 8 (explicit header+CRC) + SER
        val nSymbol = 4.25 + 8.0 + ser
        // Tsym = 2^SF/BW: 2^SF мкс / BW_кГц = мс (2048/250 ≈ 8.2 мс при SF11/250 кГц).
        return nSymbol * tsSymUs / m.bandwidthKhz
    }

    /** Скользящий бюджет TX за окно [BUDGET_WINDOW_MS] мс. */
    class Budget(private val windowMs: Long = BUDGET_WINDOW_MS) {
        private data class Tx(val atMs: Long, val airtimeMs: Double)

        private val txs = ArrayDeque<Tx>()

        /** Учесть передачу (наш requestPosition и подобные) на момент [atMs]. */
        fun addTx(atMs: Long, airtimeMs: Double) {
            txs.addLast(Tx(atMs, airtimeMs))
            prune(atMs)
        }

        private fun prune(now: Long) {
            while (txs.isNotEmpty() && now - txs.first().atMs > windowMs) txs.removeFirst()
        }

        /** Суммарный airtime наших передач за окно, мс. */
        fun usedMs(now: Long): Double {
            prune(now)
            return txs.sumOf { it.airtimeMs }
        }

        /**
         * Разрешено ли ускорение: `used + perTxAirtime·(window/period)`
         * ≤ headroom·limit·window.
         */
        fun allows(periodMs: Long, perTxAirtimeMs: Double, dutyCycleLimitPct: Double, now: Long): Boolean {
            val projected = usedMs(now) + perTxAirtimeMs * windowMs / periodMs.toDouble()
            return projected <= dutyCycleLimitPct / 100.0 * windowMs * BUDGET_HEADROOM
        }
    }

    /** Окно бюджета, мс (час — как окно duty cycle в прошивке). */
    const val BUDGET_WINDOW_MS = 3_600_000L

    /** Запас бюджета для ускорения: прогноз ≤ 0.8·лимит (20% на прочий TX). */
    const val BUDGET_HEADROOM = 0.8

    /** Минимальный duty cycle для права на ускорение пинга: EU_868 = 10. */
    const val MIN_DUTY_CYCLE_PCT_FOR_FAST = 10.0

    /** Нижняя граница диапазона EU_868, МГц. */
    const val EU868_BAND_START_MHZ = 869.4

    /** Верхняя граница диапазона EU_868, МГц. */
    const val EU868_BAND_END_MHZ = 869.65

    /** Типичная длина payload ответа на requestPosition (POSITION_APP), байт. */
    const val PING_RESPONSE_PAYLOAD_BYTES = 16

    /**
     * Решение об ускорении пинга (T2.1):
     *  - диапазон частот региона обязан быть 869.4–869.65 МГц (EU_868);
     *  - лимит duty cycle ≥ 10%;
     *  - бюджет за час: `(airtime/period + прочий TX) ≤ 0.8·лимит`.
     */
    fun canSpeedUpPing(
        freqStartMhz: Double,
        freqEndMhz: Double,
        dutyCycleLimitPct: Double,
        budget: Budget,
        airtimeMs: Double,
        fastPeriodMs: Long,
        nowMs: Long,
    ): Boolean {
        val bandOk = freqStartMhz >= EU868_BAND_START_MHZ - 1e-6 &&
            freqEndMhz <= EU868_BAND_END_MHZ + 1e-6 &&
            freqEndMhz > freqStartMhz
        if (!bandOk) return false
        if (dutyCycleLimitPct < MIN_DUTY_CYCLE_PCT_FOR_FAST) return false
        return budget.allows(fastPeriodMs, airtimeMs, dutyCycleLimitPct, nowMs)
    }
}