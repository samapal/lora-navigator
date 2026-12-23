package com.example.loranav.maps

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale

/**
 * Резервный источник DEM: api.opentopodata.org (точечные высоты).
 *
 * Ключевые факты (проверено live, ревизия 3.1):
 *  • POST `{"locations":"lat,lon|…"}` → `{"results":[{"elevation":…}]}`;
 *  • multi-dataset `v1/srtm30m,aster30m` РАБОТАЕТ (HTTP 200, dataset=srtm30m,
 *    31.0 м в 47.4877,40.0806) ⇒ ветка «переключение по широте» НЕ нужна;
 *  • 100 точек/запрос, 1 req/s, 1000 запросов/сутки ⇒ батчи ≤100, пауза
 *    ≥1100 мс, дневной бюджет в [DemDailyBudget] и дневной breaker (U3).
 *
 * Растра (`dem/`) у источника НЕТ: сетка пишется напрямую из heights,
 * через [ElevModel] НЕ семплируется (N3). Без `dem/` 3D/hillshade работает
 * из сетки, слой горизонталей скрывается — с честным бейджем, не падая.
 *
 * Вызывается ТОЛЬКО когда Mapterhorn вернул ok==0 (частичный Mapterhorn
 * НЕ добивается здесь — квота OpenTopoData дороже).
 */
class OpenTopoDataDemProvider(
    private val context: Context,
    private val breaker: DemBreaker = DemBreaker(context),
    private val budget: DemDailyBudget = DemDailyBudget(context, DAILY_REQUEST_LIMIT),
) : DemProvider {

    override val name: String = "OpenTopoData"
    override val sourceId: String = SOURCE_ID
    override val enabled: Boolean = true

    /**
     * OpenTopoData растр не отдаёт — источник всегда «частичный» по растру.
     * Работает только [sampleGrid]; вызов возвращает честный [DemResult.Failed],
     * чтобы цепочка в [MapDownloader] не ждала тайлов, которых не будет.
     */
    override suspend fun fetchTiles(
        staging: File,
        lat0: Double,
        lon0: Double,
        sizeKm: Double,
    ): DemResult = DemResult.Failed(
        "OpenTopoData не отдаёт растровые тайлы — только сетку высот",
    )

    /**
     * Сетка высот напрямую из heights источника (N3: [ElevModel] не используем,
     * `dem/` пуст). row0 = СЕВЕР.
     */
    override suspend fun sampleGrid(
        lat0: Double,
        lon0: Double,
        sizeKm: Double,
        zoom: Int,
    ): DemResult.GridData = withContext(Dispatchers.IO) {
        val geometry = DemRaster.gridGeometry(lat0, lon0, sizeKm)
        val n = geometry.gridN
        val heights = FloatArray(n * n) { Float.NaN }

        if (breaker.isTripped(SOURCE_ID)) {
            Log.w(TAG, "OpenTopoData: источник заблокирован до " +
                "${breaker.remainingMillis(SOURCE_ID) / 60000} мин " +
                "(${breaker.lastReason(SOURCE_ID)}) — сетка останется пустой")
            return@withContext DemResult.GridData(
                gridN = n, heights = heights, geometry = geometry,
                sourceId = SOURCE_ID, coverage = 0f,
            )
        }

        val coords = ArrayList<Pair<Double, Double>>(n * n)
        for (r in 0 until n) {
            coroutineContext.ensureActive()
            val lat = DemRaster.gridLat(geometry, r)
            for (c in 0 until n) {
                coords.add(lat to DemRaster.gridLon(geometry, c))
            }
        }
        val batches = coords.chunked(BATCH_SIZE)

        // Бюджет ПРОВЕРЯЕТСЯ ДО первого запроса: честный отказ, а не
        // «half-success и сожжённая квота» (критерий приёмки 3).
        if (!budget.canAfford(batches.size)) {
            breaker.trip(
                SOURCE_ID,
                startOfNextLocalDayMillis(),
                DemBreaker.Reason.DAILY_BUDGET,
            )
            Log.w(TAG, "OpenTopoData: бюджета не хватает " +
                "(${budget.used()}/${DAILY_REQUEST_LIMIT} использовано сегодня, " +
                "нужно ${batches.size} батчей) — дневной breaker до следующего дня")
            return@withContext DemResult.GridData(
                gridN = n, heights = heights, geometry = geometry,
                sourceId = SOURCE_ID, coverage = 0f,
            )
        }

        var loaded = 0
        var blocked = false
        for ((i, batch) in batches.withIndex()) {
            coroutineContext.ensureActive()
            when (val r = postBatch(batch)) {
                is OtdResult.Heights -> {
                    batch.forEachIndexed { k, (lat, lon) ->
                        val idx = indexFor(lat, lon, geometry)
                        if (idx >= 0 && !r.values[k].isNaN()) {
                            heights[idx] = r.values[k]
                            loaded++
                        }
                    }
                    budget.consume(1)
                }
                is OtdResult.RateLimited -> {
                    breaker.trip(
                        SOURCE_ID,
                        startOfNextLocalDayMillis(),
                        DemBreaker.Reason.RATE_LIMITED,
                    )
                    Log.w(TAG, "OpenTopoData: 429 на батче ${i + 1}/${batches.size} — " +
                        "дневной breaker до следующего локального дня")
                    blocked = true
                }
                is OtdResult.Forbidden -> {
                    breaker.trip(
                        SOURCE_ID,
                        startOfNextLocalDayMillis(),
                        DemBreaker.Reason.FORBIDDEN,
                    )
                    Log.w(TAG, "OpenTopoData: 403 на батче ${i + 1} — дневной breaker")
                    blocked = true
                }
                is OtdResult.NetError -> {
                    // Транзиентная сетевая ошибка: НЕ breaker (U3), но и не ретрай
                    // в лоб — пауза и следующий батч. Дневной бюджет тратится.
                    budget.consume(1)
                    Log.w(TAG, "OpenTopoData: батч ${i + 1} не получен (${r.message})")
                }
            }
            if (blocked) break
            if (i < batches.lastIndex) delay(PAUSE_MS)
        }

        val coverage = loaded.toFloat() / (n * n)
        Log.i(TAG, "OpenTopoData: grid=$n×$n loaded=$loaded coverage=" +
            "${(coverage * 100).toInt()}% blocked=$blocked")
        // BUG-6 / FIX-5: логирование в файл для диагностики.
        MapsDebugLog.log(SOURCE_ID, "sampleGrid: grid=${n}x${n} loaded=$loaded coverage=${(coverage * 100).toInt()}% blocked=$blocked budget_before=${budget.used()}/${DAILY_REQUEST_LIMIT}")
        DemResult.GridData(n, heights, geometry, SOURCE_ID, coverage)
    }

    /** Индекс узла сетки по координатам (round до ближайшего узла), −1 если вне. */
    private fun indexFor(lat: Double, lon: Double, g: DemRaster.GridGeometry): Int {
        val c = Math.round((lon - g.lonWest) / g.dLon).toInt()
        val r = Math.round((g.latNorth - lat) / g.dLat).toInt()
        return if (r in 0 until g.gridN && c in 0 until g.gridN) r * g.gridN + c else -1
    }

    // ── Сеть ───────────────────────────────────────────────────────────────

    private sealed interface OtdResult {
        class Heights(val values: FloatArray) : OtdResult
        object RateLimited : OtdResult
        object Forbidden : OtdResult
        class NetError(val message: String) : OtdResult
    }

    /**
     * POST одной батч-группы точек. Ноль ретраев на 429/403 (U3) — только
     * breaker; сетевая ошибка возвращает [OtdResult.NetError] без breaker'а.
     */
    private suspend fun postBatch(batch: List<Pair<Double, Double>>): OtdResult {
        val locations = batch.joinToString("|") { (lat, lon) ->
            String.format(Locale.ROOT, "%.6f,%.6f", lat, lon)
        }
        val payload = JSONObject().apply { put("locations", locations) }.toString()
        return withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL("$API_BASE/v1/$DATASET").openConnection()
                    as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("User-Agent", MapDownloader.USER_AGENT)
                }
                try {
                    conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    when (val code = conn.responseCode) {
                        200 -> {
                            val body = conn.inputStream.use { it.readBytes() }
                                .toString(Charsets.UTF_8)
                            val results = JSONObject(body).optJSONArray("results")
                            when {
                                results == null -> OtdResult.NetError("нет поля results")
                                results.length() != batch.size -> OtdResult.NetError(
                                    "results=${results.length()} != ${batch.size} точек",
                                )
                                else -> OtdResult.Heights(
                                    FloatArray(results.length()) { i ->
                                        results.optJSONObject(i)
                                            ?.optDouble("elevation", Double.NaN)?.toFloat()
                                            ?: Float.NaN
                                    },
                                )
                            }
                        }
                        429 -> OtdResult.RateLimited
                        403 -> OtdResult.Forbidden
                        else -> OtdResult.NetError("HTTP $code")
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrElse { t ->
                OtdResult.NetError(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    companion object {
        private const val TAG = "OpenTopoData"
        const val SOURCE_ID = "opentopodata"

        /** Multi-dataset подтверждён live (HTTP 200, dataset=srtm30m, 31.0 м). */
        const val API_BASE = "https://api.opentopodata.org"
        const val DATASET = "srtm30m,aster30m"

        /** Лимит источника: 100 точек на запрос. */
        const val BATCH_SIZE = 100

        /** ≤1 req/s: пауза ≥1100 мс между батчами. */
        const val PAUSE_MS = 1_100L

        /** Дневной бюджет источника: 1000 запросов/сутки. */
        const val DAILY_REQUEST_LIMIT = 1_000

        private const val TIMEOUT_MS = 30_000

        /**
         * Момент начала следующего локального дня — TTL дневного breaker'а (U3):
         * по его истечении источник пробуется снова, счётчик дня сбрасывается
         * сам в [DemDailyBudget].
         */
        fun startOfNextLocalDayMillis(nowMillis: Long = System.currentTimeMillis()): Long {
            val cal = Calendar.getInstance().apply {
                timeInMillis = nowMillis
                add(Calendar.DAY_OF_YEAR, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            return cal.timeInMillis
        }
    }
}

