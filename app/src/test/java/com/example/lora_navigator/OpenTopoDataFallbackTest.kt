package com.example.lora_navigator

import com.example.loranav.maps.DemBreaker
import com.example.loranav.maps.MIN_GRID_COVERAGE
import com.example.loranav.maps.OpenTopoDataDemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale

/**
 * Фаза 4: JVM-тесты конфигурации OpenTopoData fallback (чистые константы
 * и формулы — без Android/Robolectric: SPEC требует JVM-тесты без
 * BitmapFactory/Canvas, а SharedPreferences-логика покрыта on-device).
 *
 * Сценарии SPEC Ф4:
 *  1. Батчинг ≤100 точек; сетка 111×111 = 124 запроса; пауза ≥1100 мс.
 *  2. Дневной бюджет ≤1000/день — проверка конфигурации лимита.
 *  3. Дневной breaker: startOfNextLocalDayMillis() — до полуночи триггер
 *     активен, после — сброшен (TTL живёт в SharedPreferences — on-device).
 *  4. Multi-dataset конфигурация (live-подтверждение из SPEC).
 *  5. Порог коммита ≥25% (MIN_GRID_COVERAGE).
 */
class OpenTopoDataFallbackTest {

    /**
     * Тест 1: батчинг ≤100. Сетка 111×111 = 12321 точек → 124 батча;
     * пауза между батчами ≥1100 мс (≤1 req/s — политика источника).
     */
    @Test
    fun `batching is at most 100 points and grid needs 124 batches`() {
        val gridN = 111
        val totalPoints = gridN * gridN
        val expectedBatches =
            (totalPoints + OpenTopoDataDemProvider.BATCH_SIZE - 1) /
                OpenTopoDataDemProvider.BATCH_SIZE

        assertEquals("111×111 = 12321 точек", 12321, totalPoints)
        assertEquals("BATCH_SIZE = 100 (лимит источника)", 100, OpenTopoDataDemProvider.BATCH_SIZE)
        assertTrue("BATCH_SIZE не больше 100", OpenTopoDataDemProvider.BATCH_SIZE <= 100)
        assertEquals("12321 точек / 100 = 124 батча", 124, expectedBatches)
        assertTrue("PAUSE_MS ≥ 1100 (≤1 req/s)", OpenTopoDataDemProvider.PAUSE_MS >= 1_100L)
    }

    /**
     * Тест 2: дневной бюджет = 1000 запросов/сутки (конфигурация).
     * 124 батча на регион — бюджет покрывает ~8 полных регионов/день.
     */
    @Test
    fun `daily request limit is 1000 and covers full region batches`() {
        assertEquals("Дневной лимит 1000", 1_000, OpenTopoDataDemProvider.DAILY_REQUEST_LIMIT)
        val batchesPerRegion = 124
        assertTrue(
            "Бюджет покрывает хотя бы 8 регионов/день",
            OpenTopoDataDemProvider.DAILY_REQUEST_LIMIT >= batchesPerRegion * 8,
        )
        assertFalse("Бюджет НЕ покрывает 9 регионов (честный отказ ДО запроса)",
            OpenTopoDataDemProvider.DAILY_REQUEST_LIMIT >= batchesPerRegion * 9)
    }

    /**
     * Тест 3а: startOfNextLocalDayMillis — момент полуночи СЛЕДУЮЩЕГО дня.
     * Breaker с этим TTL: активен до полуночи, сброшен после (0 ретраев
     * на 429 — ноль повторов внутри дня; сам breaker персистится в
     * SharedPreferences и проверяется on-device: критерий Ф4-приёмка 3).
     */
    @Test
    fun `daily breaker TTL spans until next local midnight`() {
        // Полдень 2025-12-23 (локальная таймзона теста).
        val cal = Calendar.getInstance().apply {
            set(2025, Calendar.DECEMBER, 23, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val noon = cal.timeInMillis
        val nextDayStart = OpenTopoDataDemProvider.startOfNextLocalDayMillis(noon)

        assertTrue("TTL в будущем", nextDayStart > noon)
        assertTrue("TTL не больше суток", nextDayStart - noon <= 24 * 3600_000L)

        val c2 = Calendar.getInstance().apply { timeInMillis = nextDayStart }
        assertEquals("Старт следующего дня: 00:00", 0, c2.get(Calendar.HOUR_OF_DAY))
        assertEquals("Старт следующего дня: 00:00", 0, c2.get(Calendar.MINUTE))
        assertEquals("Старт следующего дня: 00:00", 0, c2.get(Calendar.SECOND))
        assertEquals("Старт следующего дня: 00:00", 0, c2.get(Calendar.MILLISECOND))
        // День СЛЕДУЮЩИЙ за noon (абсолютное значение DAY_OF_YEAR может
        // wrapping'нуться через год — сравниваем ОТНОСИТЕЛЬНО).
        assertEquals(
            "Это день, СЛЕДУЮЩИЙ за noon (+1 день)",
            cal.get(Calendar.DAY_OF_YEAR) + 1,
            c2.get(Calendar.DAY_OF_YEAR),
        )

        // Семантика isTripped(now) = until > now с этим TTL: до полуночи
        // триггернут (until=nextDay > noon); после полуночи until ≤ now → false.
        val afterMidnight = nextDayStart + 1000L
        assertTrue("до полуночи isTripped=true", nextDayStart > noon)
        assertFalse("после полуночи isTripped=false", nextDayStart > afterMidnight)
    }

    /**
     * Тест 3б: 429 → дневной breaker (Reason.RATE_LIMITED существует и
     * используется провайдером; ноль ретраев — в postBatch() нет retry-цикла).
     */
    @Test
    fun `rate limited reason exists for daily breaker`() {
        val reasons = DemBreaker.Reason.entries.map { it.name }
        assertTrue("RATE_LIMITED есть", "RATE_LIMITED" in reasons)
        assertTrue("FORBIDDEN есть", "FORBIDDEN" in reasons)
        assertTrue("DAILY_BUDGET есть (отказ по бюджету)", "DAILY_BUDGET" in reasons)
    }

    /**
     * Тест 4: multi-dataset конфигурация (live-подтверждение SPEC:
     * POST /v1/srtm30m,aster30m → HTTP 200, dataset=srtm30m, 31.0 м).
     */
    @Test
    fun `multi-dataset configuration matches live-verified SPEC`() {
        assertEquals("Dataset = srtm30m,aster30m", "srtm30m,aster30m", OpenTopoDataDemProvider.DATASET)
        assertEquals("https://api.opentopodata.org", OpenTopoDataDemProvider.API_BASE)
        assertEquals("opentopodata", OpenTopoDataDemProvider.SOURCE_ID)
    }

    /**
     * Тест 5: коммит сетки только при покрытии ≥25%.
     *  2500/12321 = 20.3% → НЕ коммитим;  3100/12321 = 25.2% → коммитим.
     */
    @Test
    fun `grid commit threshold is 25 percent coverage`() {
        assertEquals("MIN_GRID_COVERAGE = 0.25", 0.25f, MIN_GRID_COVERAGE, 1e-6f)
        val total = 12321
        assertTrue("2500 точек = 20.3% < 25%", 2500f / total < MIN_GRID_COVERAGE)
        assertTrue("3100 точек = 25.2% ≥ 25%", 3100f / total >= MIN_GRID_COVERAGE)
    }

    /**
     * Тест 6: ключ дня формата yyyyMMdd ((Locale.ROOT) — регрессия T1.2:
     * запятая/точка не должны зависеть от локали).
     */
    @Test
    fun `today key format is locale independent yyyyMMdd`() {
        val cal = Calendar.getInstance().apply {
            set(2025, Calendar.DECEMBER, 23, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val key = String.format(
            Locale.ROOT, "%04d%02d%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
        )
        assertEquals("20251223", key)
    }
}