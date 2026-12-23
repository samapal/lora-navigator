package com.example.loranav.maps

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * Основной источник DEM: tiles.mapterhorn.com (WebP, 512×512, VP8L lossless).
 *
 * Ключевые факты (проверено live, revизия 3.1):
 *  • TileJSON: encoding=terrarium, tileSize=512; maxzoom в TileJSON ОТСУТСТВУЕТ,
 *    фактически z13 → 404, z9..12 → 200 ⇒ [DemRaster.MAPTERHORN_MAX_ZOOM] = 12;
 *  • z12@512px = 12.9 м/px на широте 47.5° = standard z13@256px ⇒ квадрантная
 *    нарезка даёт нативный [DemRaster.NATIVE_DEM_ZOOM] БЕЗ ресемплинга;
 *  • тайл 12/2504/1432.webp = 59 070 Б, пиксель (14,254) → h = 31.50 м
 *    (эталон OpenTopoData srtm30m в этой точке — 31.0 м).
 *
 * N1 (корректность, не оптимизация): итерируем ВЫХОДНЫЕ тайлы standard 256px;
 * дедуплицируются ТОЛЬКО сетевые запросы родителей; каждый выходной тайл
 * записывается со своего квадранта — дыр в dem/ не остаётся, иначе
 * Region.demZoomRange врёт о покрытии.
 */
class MapterhornDemProvider(
    context: Context,
    private val breaker: DemBreaker = DemBreaker(context),
) : DemProvider {

    override val name: String = "Mapterhorn"
    override val sourceId: String = SOURCE_ID
    override val enabled: Boolean = true

    /**
     * Скачать и нарезать тайлы региона.
     *
     * @return [DemResult.TilesWritten]; при ok==0 — [DemResult.Failed]
     *   (фолбэк на OpenTopoData решает вызывающий, см. MapDownloader).
     */
    override suspend fun fetchTiles(
        staging: File,
        lat0: Double,
        lon0: Double,
        sizeKm: Double,
    ): DemResult {
        if (breaker.isTripped(SOURCE_ID)) {
            return DemResult.Failed(
                "Mapterhorn: источник заблокирован до " +
                    formatDeadline(breaker.remainingMillis(SOURCE_ID)) +
                    " (" + breaker.lastReason(SOURCE_ID) + ")",
                tripped = true,
            )
        }

        val zooms = TileStore.DEFAULT_DEM_ZOOMS
        val outputs = MapDownloader.tilesForBbox(lat0, lon0, sizeKm, zooms)
        if (outputs.isEmpty()) {
            return DemResult.Failed("Mapterhorn: пустой список тайлов для bbox")
        }
        val plan = DemRaster.planParents(outputs)
        val outputsByZoom = outputs.groupingBy { it.first }.eachCount()
        val z12Parents = plan.parents.count { it.first == DemRaster.MAPTERHORN_MAX_ZOOM }
        Log.i(
            TAG,
            "fetchTiles staging=${staging.absolutePath} outputs=${outputs.size} " +
                "byZoom=$outputsByZoom parents=${plan.parents.size} z12Parents=$z12Parents",
        )
        // BUG-6 / FIX-5: логирование в файл для диагностики без logcat.
        MapsDebugLog.log(SOURCE_ID, "fetchTiles: outputs=${outputs.size} byZoom=$outputsByZoom parents=${plan.parents.size}")

        var lastError = ""
        var sourceBlocked = false

        // Выходные тайлы: z/x/y выходного standard 256px тайла + квадрант родителя.
        val work = outputs.map { (z, x, y) ->
            OutTile(z, x, y, x % 2, y % 2)
        }

        // [0]=ok, [1]=ok404, [2]=failed. Мутируется только в writer-корутине.
        val counters = intArrayOf(0, 0, 0)
        // BUG-6 FIX: счётчики по родителям (для честной классификации).
        val parentCounters = intArrayOf(0, 0, 0) // [0]=ok, [1]=ok404, [2]=failed

        coroutineScope {
            // Дедуп СЕТИ: каждый уникальный родитель z≤12 качается ровно ОДИН раз
            // (≤2 параллельно через Semaphore). Writer берёт своего родителя из
            // кэша и режет свой квадрант — дыр в dem/ не остаётся (N1).
            // BUG-6 FIX: кэш хранит РЕЗУЛЬТАТ (sealed ParentFetch), а не только Bitmap.
            val cache = java.util.concurrent.ConcurrentHashMap<Triple<Int, Int, Int>, ParentFetch>()

            val loader = launch {
                val semaphore = Semaphore(MAPTERHORN_PARALLELISM)
                for (parent in plan.parents) {
                    coroutineContext.ensureActive()
                    if (breaker.isTripped(SOURCE_ID)) break
                    // BUG-6 FIX: fetchWebp теперь возвращает ParentFetch вместо Bitmap?
                    val result = runCatching {
                        semaphore.withPermit {
                            fetchWebp(parent.first, parent.second, parent.third)
                        }
                    }.getOrElse { t ->
                        // Сетевая ошибка после ретрая → failed.
                        MapsDebugLog.log(SOURCE_ID, "parent ${parent.first}/${parent.second}/${parent.third}: exception ${t.message}")
                        ParentFetch.NetError(t.message ?: t.javaClass.simpleName)
                    }
                    // BUG-6 FIX: классификация результата родителя.
                    when (result) {
                        is ParentFetch.Image -> {
                            parentCounters[0]++
                            MapsDebugLog.log(SOURCE_ID, "parent ${parent.first}/${parent.second}/${parent.third}: ok 512x512")
                        }
                        is ParentFetch.Missing404 -> {
                            // 404 при z≤12 → failed (SPEC A: ошибка покрытия, НЕ ok404).
                            parentCounters[2]++
                            MapsDebugLog.log(SOURCE_ID, "parent ${parent.first}/${parent.second}/${parent.third}: 404 (z≤12 → failed)")
                        }
                        is ParentFetch.NetError -> {
                            parentCounters[2]++
                            MapsDebugLog.log(SOURCE_ID, "parent ${parent.first}/${parent.second}/${parent.third}: netError → failed")
                        }
                        is ParentFetch.Blocked -> {
                            parentCounters[2]++
                            MapsDebugLog.log(SOURCE_ID, "parent ${parent.first}/${parent.second}/${parent.third}: blocked → failed")
                        }
                    }
                    cache[parent] = result
                }
            }

            val writer = launch {
                // Дожидаемся ВСЕХ загрузок: writer'у нужны все родители сразу,
                // иначе partail-кэш гонял бы повторы. Join в цикле ниже всё равно
                // был бы, поэтому один явный join перед писом.
                loader.join()
                for (t in work) {
                    coroutineContext.ensureActive()
                    val parent = Triple(t.z - 1, t.x / 2, t.y / 2)
                    val out = File(staging, "dem/${t.z}/${t.x}/${t.y}.png")
                    val result = cache[parent]

                    if (result == null || result is ParentFetch.NetError || result is ParentFetch.Blocked) {
                        // Родитель не загружен (404/сеть/блокировка) → failed.
                        if (breaker.isTripped(SOURCE_ID)) {
                            sourceBlocked = true
                            lastError = "Mapterhorn: источник заблокирован (429/403) — " +
                                breaker.lastReason(SOURCE_ID)
                            break
                        }
                        counters[2]++
                        Log.w(TAG, "нет родителя ${parent.first}/${parent.second}/${parent.third} " +
                            "для выхода ${t.z}/${t.x}/${t.y}")
                        continue
                    }

                    if (result is ParentFetch.Missing404) {
                        // 404 при z≤12 → failed (SPEC A: ошибка покрытия, НЕ ok404).
                        counters[2]++
                        Log.w(TAG, "родитель ${parent.first}/${parent.second}/${parent.third}: 404 (z≤12 → failed)")
                        continue
                    }

                    // result is ParentFetch.Image
                    val bmp = (result as ParentFetch.Image).bitmap
                    val sliced = sliceToTerrariumPng(bmp, t.dx, t.dy)
                    if (sliced == null) {
                        counters[2]++
                        lastError = "Mapterhorn ${t.z}/${t.x}/${t.y}: сбой нарезки/PNG"
                        Log.w(TAG, lastError)
                        continue
                    }

                    out.parentFile?.mkdirs()
                    out.writeBytes(sliced)
                    counters[0]++
                }
            }

            writer.join()
            loader.cancelAndJoin()

            for (entry in cache.values) {
                if (entry is ParentFetch.Image) {
                    entry.bitmap.recycle()
                }
            }
        }
        val ok = counters[0]
        val ok404 = counters[1]
        val failed = counters[2]

        val writtenByZoom = File(staging, "dem").let { root ->
            if (!root.isDirectory) emptyMap<Int, Int>()
            else root.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".png") && TileStore.isPng(it) }
                .groupingBy { it.parentFile?.parentFile?.name?.toIntOrNull() ?: -1 }
                .eachCount()
        }
        Log.i(TAG, "Mapterhorn: ok=$ok ok404=$ok404 failed=$failed " +
            "parents=${plan.parents.size} blocked=$sourceBlocked writtenByZoom=$writtenByZoom")
        // BUG-6 FIX: логирование итога в файл.
        MapsDebugLog.log(SOURCE_ID, "fetchTiles done: ok=$ok ok404=$ok404 failed=$failed parents=${plan.parents.size} blocked=$sourceBlocked writtenByZoom=$writtenByZoom")
        return when {
            // ok > 0 при partial — коммитим частичные тайлы (F): сетку
            // семплируем с NaN-дырами, OpenTopoData квоту НЕ тратим.
            ok > 0 -> DemResult.TilesWritten(
                tilesWritten = ok,
                partial = (failed > 0 || ok404 > 0),
                ok404 = ok404,
                failed = failed,
            )
            sourceBlocked -> DemResult.Failed(
                lastError.ifEmpty { "Mapterhorn: источник заблокирован (429/403)" },
                tripped = true,
                ok404 = ok404,
                failed = failed,
            )
            else -> DemResult.Failed(
                lastError.ifEmpty { "Mapterhorn: ни одного тайла (все 404/ошибки)" },
                ok404 = ok404,
                failed = failed,
            )
        }
    }

    /** Выходной тайл + квадрант родителя, из которого он вырезается. */
    private data class OutTile(
        val z: Int,
        val x: Int,
        val y: Int,
        val dx: Int,
        val dy: Int,
    )

    /**
     * BUG-6 FIX: Результат загрузки родителя (sealed вместо Bitmap?).
     * Позволяет честно классифицировать: ok / 404 (z≤12 → failed) / сетевая ошибка / блокировка.
     */
    private sealed interface ParentFetch {
        data class Image(val bitmap: Bitmap) : ParentFetch
        object Missing404 : ParentFetch
        data class NetError(val reason: String) : ParentFetch
        object Blocked : ParentFetch
    }

    /**
     * Сетка высот семплируется из СКАЧАННЫХ dem/ тайлов через [ElevModel]
     * (единый источник правды, bilinear).
     *
     * @param zoom зум семплирования передаёт вызывающий (N3: [ElevModel.TILE_PX]
     *   приватен, own-констант в провайдере не держим). Если у нас есть z13
     *   (квадранты z12) — семплируем из него, иначе откатываемся на z12.
     */
    override suspend fun sampleGrid(
        lat0: Double,
        lon0: Double,
        sizeKm: Double,
        zoom: Int,
    ): DemResult.GridData = withContext(Dispatchers.IO) {
        val geometry = DemRaster.gridGeometry(lat0, lon0, sizeKm)
        val n = geometry.gridN
        val heights = FloatArray(n * n)

        val root = stagingRootForSampling
            ?: return@withContext emptyGrid(geometry)
        // ElevModel сам добавляет "dem/" внутри (tileAt → "$tilesDir/dem/z/x/y.png"),
        // поэтому передаём КОРЕНЬ региона, а не File(root, "dem").
        val model = ElevModel(root)
        // BUG-4 FIX: зум ЯВНО, без молчаливой деградации (N3).
        // Запрошенный 13 остаётся 13. Дыры → NaN → coverage честно падает;
        // <25% → сетка не коммитится (существующая логика), растр ok>0 коммитится (SPEC F).
        val sampleZoom = sampleZoomFor(zoom)
        Log.i(TAG, "sampleGrid root=${root.absolutePath} requestedZoom=$zoom sampleZoom=$sampleZoom (explicit, no silent degradation)")

        // DIAG (D0): отметка старта — в логе видно, что sampleGrid ДОШЁЛ до
        // семплирования (до этого лог молчал, и «зависший worker» был
        // неотличим от «медленного»).
        MapsDebugLog.log(SOURCE_ID, "sampleGrid START: n=$n zoom=$sampleZoom points=${n * n}")
        val t0 = System.currentTimeMillis()

        var filled = 0
        for (r in 0 until n) {
            coroutineContext.ensureActive()
            val lat = DemRaster.gridLat(geometry, r)
            for (c in 0 until n) {
                val lon = DemRaster.gridLon(geometry, c)
                val h = runCatching { model.elevation(lat, lon, sampleZoom) }.getOrNull()
                val meters = h?.meters
                if (meters == null || meters.isNaN() || meters <= DemRaster.NO_DATA_THRESHOLD) {
                    heights[r * n + c] = Float.NaN
                } else {
                    heights[r * n + c] = meters.toFloat()
                    filled++
                }
            }
            // Прогресс по строкам сетки (сводка раз в 10% строк — не спам):
            // позволяет отличить «висит намертво» от «медленно считается».
            if (r % (n / 10 + 1) == 0) {
                MapsDebugLog.log(
                    SOURCE_ID,
                    "sampleGrid progress: row $r/$n elapsed=${System.currentTimeMillis() - t0}ms",
                )
            }
        }

        val coverage = filled.toFloat() / (n * n)
        Log.i(TAG, "sampleGrid coverage=${(coverage * 100).toInt()}% filled=$filled/${n * n}")
        // BUG-6 / FIX-5: логирование в файл для диагностики.
        MapsDebugLog.log(SOURCE_ID, "sampleGrid: zoom=$sampleZoom coverage=${(coverage * 100).toInt()}% filled=$filled/${n * n} NaN=${n * n - filled}")
        DemResult.GridData(n, heights, geometry, sourceId, coverage)
    }

    /**
     * BUG-4 FIX: Явный зум семплирования без молчаливой деградации.
     *
     * Запрошенный 13 остаётся 13. Если запрошенный зум выше нативного z13,
     * обрезаем сверху. Если ниже минимального DEM-зума (10), поднимаем снизу.
     *
     * Дыры → NaN → coverage честно падает; <25% → сетка не коммитится
     * (существующая логика), растр ok>0 коммитится (SPEC F).
     *
     * @param requestedZoom запрошенный зум от вызывающего.
     * @return зум в диапазоне [DEFAULT_DEM_ZOOMS.first, NATIVE_DEM_ZOOM].
     */
    fun sampleZoomFor(requestedZoom: Int): Int {
        return requestedZoom.coerceIn(
            TileStore.DEFAULT_DEM_ZOOMS.first,
            DemRaster.NATIVE_DEM_ZOOM,
        )
    }

    /**
     * DIAGNOSTIC ONLY: Выбор зума семплирования по наличию PNG в dem/.
     *
     * BUG-4 FIX: больше НЕ используется в sampleGrid. Оставлена для диагностики
     * (можно логировать, если нужно проверить, какие зумы реально записаны).
     */
    @Suppress("unused")
    private fun pickSampleZoomDiagnostic(root: File, requestedZoom: Int): Int {
        val maxZoom = minOf(requestedZoom, DemRaster.NATIVE_DEM_ZOOM)
        val minZoom = TileStore.DEFAULT_DEM_ZOOMS.first
        val demRoot = File(root, "dem")
        if (!demRoot.isDirectory) return maxZoom
        val presentZooms = demRoot.listFiles()
            ?.mapNotNull { it.name.toIntOrNull() }
            ?.filter { it in minZoom..maxZoom }
            ?.sortedDescending()
            .orEmpty()
        return presentZooms.firstOrNull() ?: maxZoom
    }

    private fun emptyGrid(geometry: DemRaster.GridGeometry) =
        DemResult.GridData(
            gridN = geometry.gridN,
            heights = FloatArray(geometry.gridN * geometry.gridN) { Float.NaN },
            geometry = geometry,
            sourceId = sourceId,
            coverage = 0f,
        )

    // ── Сеть ───────────────────────────────────────────────────────────────

    /**
     * Одна попытка GET webp-тайла.
     *
     * BUG-6 FIX: возвращает ParentFetch вместо Bitmap? для честной классификации.
     *
     * 429/403 → trip breaker'а с TTL (U3) и Blocked.
     * Сетевая ошибка → 1 ретрай, breaker НЕ трогаем (U3: транзиентный сбой
     * не должен уводить источник в «холод» на часы).
     */
    private suspend fun fetchWebp(z: Int, x: Int, y: Int): ParentFetch {
        var lastNetError: String? = null
        repeat(MAPTERHORN_NET_ATTEMPTS + 1) {
            coroutineContext.ensureActive()
            when (val r = fetchWebpOnce(z, x, y)) {
                is WebpResult.Image -> {
                    // Пауза ≥150 мс даже перед первым запросом: ≤2 параллельных
                    // и 150–250 мс пауза — политика вежливости источника.
                    delay(MAPTERHORN_PAUSE_MS)
                    return ParentFetch.Image(r.bitmap)
                }
                is WebpResult.RateLimited -> {
                    breaker.trip(
                        SOURCE_ID,
                        System.currentTimeMillis() + DemBreaker.ttlFor429(r.retryAfterSeconds),
                        DemBreaker.Reason.RATE_LIMITED,
                    )
                    Log.w(TAG, "Mapterhorn $z/$x/$y: 429 — breaker TTL " +
                        DemBreaker.ttlFor429(r.retryAfterSeconds) / 1000 + " c")
                    return ParentFetch.Blocked
                }
                is WebpResult.Forbidden -> {
                    breaker.trip(
                        SOURCE_ID,
                        System.currentTimeMillis() + DemBreaker.TTL_FORBIDDEN_MS,
                        DemBreaker.Reason.FORBIDDEN,
                    )
                    Log.w(TAG, "Mapterhorn $z/$x/$y: 403 — breaker 24 ч")
                    return ParentFetch.Blocked
                }
                is WebpResult.Missing -> {
                    Log.w(TAG, "Mapterhorn $z/$x/$y: 404 — нет покрытия")
                    return ParentFetch.Missing404
                }
                is WebpResult.NetError -> lastNetError = r.message
            }
        }
        Log.w(TAG, "Mapterhorn $z/$x/$y: сетевая ошибка — $lastNetError")
        return ParentFetch.NetError(lastNetError ?: "unknown")
    }

    private sealed interface WebpResult {
        class Image(val bitmap: Bitmap) : WebpResult
        class RateLimited(val retryAfterSeconds: Long?) : WebpResult
        object Forbidden : WebpResult
        object Missing : WebpResult
        class NetError(val message: String) : WebpResult
    }

    private suspend fun fetchWebpOnce(z: Int, x: Int, y: Int): WebpResult =
        withContext(Dispatchers.IO) {
            val url = "$MAPTERHORN_BASE/$z/$x/$y.webp"
            runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = MAPTERHORN_TIMEOUT_MS
                    readTimeout = MAPTERHORN_TIMEOUT_MS
                    setRequestProperty("User-Agent", MapDownloader.USER_AGENT)
                }
                try {
                    val t0 = System.currentTimeMillis()
                    when (val code = conn.responseCode) {
                        200 -> {
                            val bytes = conn.getInputStream().use { it.readBytes() }
                            val opts = BitmapFactory.Options().apply {
                                inPreferredConfig = Bitmap.Config.ARGB_8888
                                inMutable = false
                            }
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                            val dt = System.currentTimeMillis() - t0
                            Log.i(TAG, "GET $url -> 200 bytes=${bytes.size} " +
                                "decode=${bmp?.width}x${bmp?.height} ${dt}ms")
                            if (bmp == null) {
                                WebpResult.NetError("декод webp вернул null (z$z/$x/$y)")
                            } else if (bmp.width != DemRaster.MAPTERHORN_PX ||
                                bmp.height != DemRaster.MAPTERHORN_PX
                            ) {
                                // Не 512×512 — НЕ молчим и не ресемплим: честная ошибка.
                                WebpResult.NetError(
                                    "ожидали ${DemRaster.MAPTERHORN_PX}×${DemRaster.MAPTERHORN_PX}, " +
                                        "получили ${bmp.width}×${bmp.height} (z$z/$x/$y)",
                                ).also { bmp.recycle() }
                            } else {
                                WebpResult.Image(bmp)
                            }
                        }
                        404 -> {
                            Log.w(TAG, "GET $url -> 404")
                            WebpResult.Missing
                        }
                        403 -> {
                            Log.w(TAG, "GET $url -> 403")
                            WebpResult.Forbidden
                        }
                        429 -> {
                            Log.w(TAG, "GET $url -> 429 retry-after=${conn.getHeaderField("Retry-After")}")
                            WebpResult.RateLimited(
                                conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull(),
                            )
                        }
                        else -> {
                            Log.w(TAG, "GET $url -> HTTP $code")
                            WebpResult.NetError("HTTP $code (z$z/$x/$y)")
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrElse { t ->
                Log.w(TAG, "GET $url -> exception ${t.message ?: t.javaClass.simpleName}")
                WebpResult.NetError(t.message ?: t.javaClass.simpleName)
            }
        }

    // ── Растр ──────────────────────────────────────────────────────────────

    /**
     * Нарезать 512×512 на квадрант (dx,dy) и перекодировать в Terrarium PNG.
     *
     * Ресемплинга нет: пиксель квадранта (qx,qy) = source[(dy*256+qy)*512 +
     * (dx*256+qx)]. PNG-компрессия lossless ⇒ RGB бит-в-бит.
     */
    private fun sliceToTerrariumPng(bmp: Bitmap, dx: Int, dy: Int): ByteArray? =
        runCatching {
            val srcSize = DemRaster.MAPTERHORN_PX
            if (bmp.width != srcSize || bmp.height != srcSize) return null

            val argb = IntArray(srcSize * srcSize)
            bmp.getPixels(argb, 0, srcSize, 0, 0, srcSize, srcSize)

            val quadrant = DemRaster.sliceQuadrant(argb, srcSize, dx, dy)
            val heights = DemRaster.decodeTerrariumPixels(quadrant, DemRaster.QUADRANT_PX)

            // Heights → Terrarium RGB → PNG.
            val out = IntArray(DemRaster.QUADRANT_PX * DemRaster.QUADRANT_PX)
            for (i in heights.indices) {
                val (r, g, b) = DemRaster.encodeTerrarium(heights[i].toDouble())
                out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }

            val result = Bitmap.createBitmap(
                out, DemRaster.QUADRANT_PX, DemRaster.QUADRANT_PX, Bitmap.Config.ARGB_8888,
            )
            val bos = ByteArrayOutputStream()
            // PNG 100 — lossless; RGB бит-в-бит.
            check(result.compress(Bitmap.CompressFormat.PNG, 100, bos)) {
                "PNG compress failed"
            }
            result.recycle()
            bos.toByteArray()
        }.getOrElse { t ->
            Log.w(TAG, "sliceToTerrariumPng: ${t.message ?: t.javaClass.simpleName}")
            null
        }

    private fun formatDeadline(remainingMillis: Long): String {
        val mins = remainingMillis / 60000
        return if (mins >= 60) "${mins / 60} ч" else "$mins мин"
    }

    companion object {
        private const val TAG = "MapterhornDem"
        const val SOURCE_ID = "mapterhorn"
        const val MAPTERHORN_BASE = "https://tiles.mapterhorn.com"

        /** ≤2 параллельных запроса (вежливость источника). */
        private const val MAPTERHORN_PARALLELISM = 2

        /** Пауза между запросами: 150–250 мс. */
        private const val MAPTERHORN_PAUSE_MS = 200L

        private const val MAPTERHORN_TIMEOUT_MS = 20_000

        /** 1 ретрай на СЕТЕВУЮ ошибку (не на 429/403). */
        private const val MAPTERHORN_NET_ATTEMPTS = 1

        /**
         * Каталог, из которого [sampleGrid] читает dem/ тайлы.
         *
         * Выставляется MapDownloader перед вызовом (staging или уже
         * закоммиченный регион). По умолчанию — последний закоммиченный.
         */
        @Volatile
        var stagingRootForSampling: File? = null

        /**
         * BUG-6 FIX: Чистая функция классификации результата родителя.
         *
         * SPEC A: «404 внутри z≤12 — ошибка покрытия», НЕ ok404.
         * ok404 зарезервирован для z>12 (в текущем плане родителей z9..12 он должен быть 0).
         *
         * @param z зум родителя (≤12 для Mapterhorn).
         * @param httpCode HTTP-код ответа (200, 404, 429, 403, 5xx) или null при сетевой ошибке.
         * @param netError сообщение сетевой ошибки или null если HTTP-код получен.
         * @return Ok | Ok404 | Failed.
         */
        enum class ParentClass { Ok, Ok404, Failed }

        fun classifyParent(z: Int, httpCode: Int?, netError: String?): ParentClass {
            // Сетевая ошибка после ретрая → failed.
            if (netError != null) return ParentClass.Failed
            // HTTP-код отсутствует (не должно быть, но защищаемся).
            if (httpCode == null) return ParentClass.Failed
            // 200 → ok (успешная загрузка).
            if (httpCode == 200) return ParentClass.Ok
            // 404 при z≤12 → failed (SPEC A: ошибка покрытия, НЕ ok404).
            if (httpCode == 404 && z <= DemRaster.MAPTERHORN_MAX_ZOOM) return ParentClass.Failed
            // 404 при z>12 → ok404 (зарезервировано, но в текущем плане не используется).
            if (httpCode == 404 && z > DemRaster.MAPTERHORN_MAX_ZOOM) return ParentClass.Ok404
            // Любой другой HTTP-код (429, 403, 5xx) → failed.
            return ParentClass.Failed
        }

        /**
         * BUG-4 FIX: Статическая версия sampleZoomFor для JVM-тестов.
         * Дублирует логику instance-метода, но без зависимости от Context.
         *
         * @param requestedZoom запрошенный зум от вызывающего.
         * @return зум в диапазоне [DEFAULT_DEM_ZOOMS.first, NATIVE_DEM_ZOOM].
         */
        fun sampleZoomFor(requestedZoom: Int): Int {
            return requestedZoom.coerceIn(
                TileStore.DEFAULT_DEM_ZOOMS.first,
                DemRaster.NATIVE_DEM_ZOOM,
            )
        }
    }
}