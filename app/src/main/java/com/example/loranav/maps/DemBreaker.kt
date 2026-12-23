package com.example.loranav.maps

import android.content.Context
import android.content.SharedPreferences
import java.util.Locale

/**
 * Circuit-breaker с TTL (уточнение U3).
 *
 * Смысл: транзиентный 429/403 НЕ должен навсегда уводить источник в fallback.
 * Breaker remembers дедлайн `untilEpochMillis`; по истечении TTL источник
 * снова пробуется. Сетевые ошибки (IOException/timeout) в breaker НЕ пишутся —
 * на них действует короткий ретрай, а не «холод» на часы.
 *
 * Состояние персистится в SharedPreferences, поэтому breaker переживает
 * перезапуск процесса (критерий приёмки 3).
 */
class DemBreaker(context: Context, private val prefsName: String = "dem_breaker") {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    /** Причина срабатывания breaker'а. */
    enum class Reason { RATE_LIMITED, FORBIDDEN, DAILY_BUDGET }

    /**
     * Зафиксировать блокировку источника до [untilEpochMillis].
     *
     * @param reason причина — нужна только для диагностики в отчёте.
     */
    fun trip(source: String, untilEpochMillis: Long, reason: Reason) {
        prefs.edit()
            .putLong(keyUntil(source), untilEpochMillis)
            .putString(keyReason(source), reason.name)
            .apply()
    }

    /** Сбросить блокировку (используется в тестах и при явном «повторить»). */
    fun reset(source: String) {
        prefs.edit().remove(keyUntil(source)).remove(keyReason(source)).apply()
    }

    /**
     * Заблокирован ли источник прямо сейчас.
     *
     * @param nowMillis текущее время (параметр — для детерминированных тестов).
     */
    fun isTripped(source: String, nowMillis: Long = System.currentTimeMillis()): Boolean =
        prefs.getLong(keyUntil(source), 0L) > nowMillis

    /** Сколько ждать до повторной попытки, мс (0 — не заблокирован). */
    fun remainingMillis(source: String, nowMillis: Long = System.currentTimeMillis()): Long =
        (prefs.getLong(keyUntil(source), 0L) - nowMillis).coerceAtLeast(0L)

    /** Причина последней блокировки (для отчёта/lastError). */
    fun lastReason(source: String): String =
        prefs.getString(keyReason(source), "") ?: ""

    // ── Degrade TTL (U3) ───────────────────────────────────────────────────

    companion object {
        /** 429: минимум час, либо Retry-After сервера, если он больше. */
        const val TTL_RATE_LIMIT_MS = 60 * 60 * 1000L

        /** 403: сутки — транзиентный, но дорогой по времени. */
        const val TTL_FORBIDDEN_MS = 24 * 60 * 60 * 1000L

        /**
         * TTL для 429 с учётом заголовка Retry-After.
         *
         * @param retryAfterSeconds значение заголовка, null если нет.
         * @return max(Retry-After, [TTL_RATE_LIMIT_MS]).
         */
        fun ttlFor429(retryAfterSeconds: Long?): Long =
            if (retryAfterSeconds == null || retryAfterSeconds <= 0) TTL_RATE_LIMIT_MS
            else maxOf(TTL_RATE_LIMIT_MS, retryAfterSeconds * 1000L)

        private fun keyUntil(source: String) = "until.$source"
        private fun keyReason(source: String) = "reason.$source"
    }
}

/**
 * Дневной бюджет запросов (OpenTopoData: 1000 запросов/день).
 *
 * Счётчик и дата живут в SharedPreferences, поэтому бюджет переживает
 * перезапуск процесса. Смена локального дня сбрасывает счётчик (U3).
 */
class DemDailyBudget(
    context: Context,
    private val limitPerDay: Int,
    prefsName: String = "dem_budget",
) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    /** Ключ текущего локального дня, формат yyyyMMdd в локальной таймзоне. */
    private fun todayKey(nowMillis: Long = System.currentTimeMillis()): String {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = nowMillis }
        return String.format(
            Locale.ROOT, "%04d%02d%02d",
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH),
        )
    }

    /** Сколько запросов уже израсходовано СЕГОДНЯ (счётчик сбрасывается при смене дня). */
    fun used(nowMillis: Long = System.currentTimeMillis()): Int {
        val day = todayKey(nowMillis)
        if (prefs.getString(keyDay, "") != day) return 0
        return prefs.getInt(keyUsed, 0)
    }

    /** Сколько запросов осталось сегодня. */
    fun remaining(nowMillis: Long = System.currentTimeMillis()): Int =
        (limitPerDay - used(nowMillis)).coerceAtLeast(0)

    /**
     * Хватит ли бюджета на [batches] запросов.
     *
     * Проверка делается ПЕРЕД первым запросом (критерий приёмки 3): честный
     * отказ ДО запроса, а не « Half-success и сожжённая квота ».
     */
    fun canAfford(batches: Int, nowMillis: Long = System.currentTimeMillis()): Boolean =
        remaining(nowMillis) >= batches

    /** Учесть [n] запросов. */
    fun consume(n: Int, nowMillis: Long = System.currentTimeMillis()) {
        val day = todayKey(nowMillis)
        val cur = if (prefs.getString(keyDay, "") == day) prefs.getInt(keyUsed, 0) else 0
        prefs.edit().putString(keyDay, day).putInt(keyUsed, cur + n).apply()
    }

    private val keyDay get() = "day"
    private val keyUsed get() = "used"
}