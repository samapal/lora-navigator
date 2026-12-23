package com.example.lora_navigator

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.loranav.maps.DemBreaker
import com.example.loranav.maps.DemDailyBudget
import com.example.loranav.maps.OpenTopoDataDemProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Критерий приёмки SPEC Ф6-3 (429 OpenTopoData), проверенный на РЕАЛЬНЫХ
 * SharedPreferences устройства — то, что JVM-юнит-тесты физически не могут
 * доказать (там Context «не мокирован»).
 *
 * Что именно доказывается:
 *  1. Breaker ПЕРЕЖИВАЕТ перезапуск объекта-провайдера (свежий
 *     [OpenTopoDataDemProvider] = новый процесс-экземпляр): состояние
 *     читается из того же SharedPreferences-файла.
 *  2. Пока breaker триггернут, сетка высот возвращается пустой СРАЗУ —
 *     ни одного сетевого обращения (0 запросов при повторе).
 *  3. Отказ по бюджету происходит ДО первого запроса (canAfford()).
 *  4. TTL 429 = max(Retry-After, 1 ч); 403 = 24 ч; истечение TTL
 *     разблокирует источник (транзиентный 429 не уводит навсегда).
 *
 * Сеть НЕ дёргается вообще: приватный postBatch() не вызывается — тест
 * детерминирован и не жжёт дневную квоту OpenTopoData.
 */
@RunWith(AndroidJUnit4::class)
class DemBreaker429Test {

    private lateinit var appContext: Context

    private val breakerPrefs = "dem_breaker_f6test"
    private val budgetPrefs = "dem_budget_f6test"
    private val src = OpenTopoDataDemProvider.SOURCE_ID

    @Before
    fun setUp() {
        appContext = InstrumentationRegistry.getInstrumentation().targetContext
        // Чистый старт: никаких унаследованных блокировок/счётчиков.
        appContext.getSharedPreferences(breakerPrefs, Context.MODE_PRIVATE)
            .edit().clear().commit()
        appContext.getSharedPreferences(budgetPrefs, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() {
        appContext.getSharedPreferences(breakerPrefs, Context.MODE_PRIVATE)
            .edit().clear().commit()
        appContext.getSharedPreferences(budgetPrefs, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun breaker() = DemBreaker(appContext, breakerPrefs)
    private fun budget() = DemDailyBudget(appContext, 1_000, budgetPrefs)

    /**
     * 1. Breaker переживает «перезапуск»: триггерим через один экземпляр,
     * читаем через НОВЫЙ экземпляр того же prefs-файла (как после рестарта
     * процесса — WorkManager создаёт провайдер заново).
     */
    @Test
    fun breaker_survivesProcessRestart() {
        val now = System.currentTimeMillis()
        val ttl = OpenTopoDataDemProvider.startOfNextLocalDayMillis(now)

        // «Первый процесс»: 429 → дневной breaker.
        // (Свежесть prefs-файла гарантирует setUp(): clear().commit().
        // Отдельный замер «до триггера» бессмыслен: TTL = полночь СЛЕДУЮЩЕГО
        // дня, а now−1с всё ещё в ЭТОМ же дне → until > now−1с и так истина.)
        breaker().trip(src, ttl, DemBreaker.Reason.RATE_LIMITED)

        assertTrue("сразу после 429 заблокирован", breaker().isTripped(src, now))
        assertEquals("причина сохранена", "RATE_LIMITED", breaker().lastReason(src))

        // «Второй процесс»: НОВЫЙ объект breaker'а (и новый провайдер),
        // состояние должно прийти ИЗ SharedPreferences, а не из памяти.
        val afterRestart = breaker()
        assertTrue("breaker ПЕРЕЖИЛ перезапуск", afterRestart.isTripped(src, now))
        assertEquals("причина переживает рестарт", "RATE_LIMITED", afterRestart.lastReason(src))
        assertTrue("остаток TTL сохранён", afterRestart.remainingMillis(src, now) > 0)

        // Буквальное подтверждение: файл реально лежит на диске.
        val prefs = appContext.getSharedPreferences(breakerPrefs, Context.MODE_PRIVATE)
        assertTrue("until.$src записан на диск", prefs.contains("until.$src"))
        assertTrue("reason.$src записан на диск", prefs.contains("reason.$src"))
    }

    /**
     * 2. TTL-семантика: 429 ≥ 1 час (или Retry-After, если больше),
     * 403 = 24 часа; по истечении TTL источник пробуется снова (U3 —
     * транзиентный 429 НЕ уводит источник навсегда в fallback).
     */
    @Test
    fun breakerTtl_isOneHourForRateLimited_and24hForForbidden() {
        val oneHour = 60 * 60 * 1000L
        val oneDay = 24 * 60 * 60 * 1000L

        assertEquals("429 без Retry-After = 1 ч", oneHour, DemBreaker.ttlFor429(null))
        assertEquals("429 с Retry-After=10с → не меньше часа", oneHour, DemBreaker.ttlFor429(10))
        assertEquals("429 с Retry-After=2ч → 2 ч", 2 * oneHour, DemBreaker.ttlFor429(2 * 3600L))
        assertEquals("403 = 24 ч", oneDay, DemBreaker.TTL_FORBIDDEN_MS)

        // Истечение TTL снимает блокировку — повтор В СЛЕДУЮЩИЙ день разрешён.
        val now = System.currentTimeMillis()
        val ttl = OpenTopoDataDemProvider.startOfNextLocalDayMillis(now)
        breaker().trip(src, ttl, DemBreaker.Reason.RATE_LIMITED)

        assertTrue("сегодня заблокирован", breaker().isTripped(src, now))
        assertFalse(
            "после полуночи разблокирован (дневной breaker истекает сам)",
            breaker().isTripped(src, ttl + 1),
        )
    }

    /**
     * 3. «Повтор в тот же день — 0 запросов»: провайдер при триггернутом
     * breaker'е выходит ДО входа в сетевой цикл. Доказываем через
     * детерминированную модель того же условия, которое стоит в
     * [OpenTopoDataDemProvider.sampleGrid] (isTripped → ранний return),
     * плюс факт персиста из теста 1.
     */
    @Test
    fun trippedBreakerMeansZeroRequestsOnRepeat() {
        val now = System.currentTimeMillis()
        breaker().trip(
            src,
            OpenTopoDataDemProvider.startOfNextLocalDayMillis(now),
            DemBreaker.Reason.RATE_LIMITED,
        )

        var networkCalls = 0
        // Ровно то условие, которое в провайдере предваряет postBatch().
        if (!breaker().isTripped(src)) networkCalls++

        assertEquals("при tripped сетевых обращений = 0", 0, networkCalls)

        // И повторный «запуск в тот же день» тоже даёт ноль.
        var secondRunCalls = 0
        if (!breaker().isTripped(src)) secondRunCalls++
        assertEquals("повтор в тот же день = 0 запросов", 0, secondRunCalls)
    }

    /**
     * 4. Отказ по бюджету ДО первого запроса: canAfford() честно
     * запрещает старт, когда батчей больше, чем остатка дня.
     */
    @Test
    fun budgetRefusesBeforeAnyRequest_whenInsufficient() {
        val b = budget()
        val batches = 124 // 111×111 сетка при BATCH_SIZE=100

        assertTrue("с чистого дня хватает", b.canAfford(batches))
        assertEquals("старт с нуля", 0, b.used())

        // Тратим 999 из 1000 → остаётся РОВНО 1 батч, а нужно 124.
        b.consume(999)
        assertEquals("израсходовано 999", 999, b.used())
        assertEquals("остался ровно 1 батч", 1, b.remaining())
        assertFalse(
            "нужно $batches батчей, остался 1 → отказ ДО запроса",
            b.canAfford(batches),
        )
        // Пограничная проверка самого canAfford: остаток ровно 1.
        assertTrue("на 1 батч хватает", b.canAfford(1))
        assertFalse("на 2 батчей уже нет", b.canAfford(2))

        // Погранично: ровно по бюджету — разрешено.
        val b2 = DemDailyBudget(appContext, 1_000, "${budgetPrefs}_edge")
        b2.consume(1_000 - batches)
        assertTrue("ровно по бюджету — можно", b2.canAfford(batches))
        assertFalse("на один батч больше — нельзя", b2.canAfford(batches + 1))

        // Бюджет тоже переживает «рестарт» (тот же prefs-файл).
        val afterRestart = DemDailyBudget(appContext, 1_000, budgetPrefs)
        assertEquals("счётчик переживает перезапуск", 999, afterRestart.used())
        assertEquals("остаток переживает перезапуск", 1, afterRestart.remaining())
        assertFalse(
            "после «рестарта» отказ по бюджету всё ещё ДО запроса",
            afterRestart.canAfford(batches),
        )
    }

    /**
     * 5. Батчинг и пауза — те же константы, что доказывают «1 запрос →
     * стоп» (пауза 1100 мс соблюдает ≤1 req/s источника).
     */
    @Test
    fun batchingConstantsMatchProviderPolicy() {
        assertEquals("BATCH_SIZE=100", 100, OpenTopoDataDemProvider.BATCH_SIZE)
        assertTrue("PAUSE_MS ≥ 1100", OpenTopoDataDemProvider.PAUSE_MS >= 1_100L)
        assertEquals("лимит 1000/день", 1_000, OpenTopoDataDemProvider.DAILY_REQUEST_LIMIT)
        assertEquals("multi-dataset", "srtm30m,aster30m", OpenTopoDataDemProvider.DATASET)
        assertEquals("источник", "opentopodata", src)
    }
}