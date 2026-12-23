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

        var lastError = ""
        // 429/403 → breaker: источник не просто «не отдал тайлы», а закрыт на TTL.
        // Отличаем это от «нет покрытия», чтобы вызывающий корректно пошёл в fallback
        // и не тратил дневную квоту OpenTopoData на заведомо заблокированный путь.
        var sourceBlocked = false

        // Выходные тайлы, нормализованные в (z, x, y, dx, dy).
        val work = plan.outputParents.map { (parent, quadrant) ->
            OutTile(parent.first, parent.second, parent.third, quadrant.first, quadrant.second)
        }

        // Счётчики мутируются ТОЛЬКО в корутине-писателе и читаются после join(),
        // поэтому внешних синхронизаторов не нужно.
        val counters = intArrayOf(0, 0, 0) // [0]=ok, [1]=ok404, [2]=failed
        // Кэш родителей: мы больше НЕ храним Bitmap здесь, чтобы не recycle'ить
        // до использования, а храним флаги или сами байты? 
        // Нет, лучше вообще отказаться от глобального recycle в цикле.
        
        coroutineScope {
            // Дедуп СЕТИ: каждый уникальный родитель качается ровно ОДИН раз
            // (≤2 параллельно через Semaphore). Writer берёт из кэша свой
            // родитель и режет свой квадрант — дыр в dem/ не остаётся (N1).
            // Используем атомарную мапу для безопасного доступа из двух корутин.
            val cache = java.util.concurrent.ConcurrentHashMap<Triple<Int, Int, Int>, Bitmap>()
            
            val loader = launch {
                val semaphore = Semaphore(MAPTERHORN_PARALLELISM)
                for (parent in plan.parents) {
                    coroutineContext.ensureActive()
                    // Источник закрыт breaker'ом — не жжём оставшиеся запросы.
                    if (breaker.isTripped(SOURCE_ID)) break
                    val bmp = runCatching {
                        semaphore.withPermit {
                            fetchWebp(parent.first, parent.second, parent.third)
                        }
                    }.getOrNull()
                    // УСПЕХ кэшируется; ошибка/404 — НЕ кэшируются.
                    if (bmp != null) cache[parent] = bmp
                }
            }

            val writer = launch {
                for (t in work) {
                    coroutineContext.ensureActive()
                    val parent = Triple(t.z - 1, t.x / 2, t.y / 2)
                    val out = File(staging, "dem/${t.z}/${t.x}/${t.y}.png")

                    // Ждём завершения ВСЕХ загрузок.
                    loader.join()
                    val bmp = cache[parent]

                    if (bmp == null) {
                        // 404/ошибка = нет покрытия (плановый ok404). 
                        if (breaker.isTripped(SOURCE_ID)) {
                            sourceBlocked = true
                            lastError = "Mapterhorn: источник заблокирован (429/403) — " +
                                breaker.lastReason(SOURCE_ID)
                            break
                        }
                        counters[1]++
                        continue
                    }

                    // ВАЖНО: Мы НЕ должны вызывать bmp.recycle() здесь, 
                    // так как другие выходное тайлы могут использовать этого же родителя!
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
            
            // Освобождаем память ТОЛЬКО ПОСЛЕ завершения работы writer'а
            for (bmp in cache.values) {
                bmp.recycle()
            }
        }
        val ok = counters[0]
        val ok404 = counters[1]
        val failed = counters[2]

        Log.i(TAG, "Mapterhorn: ok=$ok ok404=$ok404 failed=$failed " +
            "parents=${plan.parents.size} blocked=$sourceBlocked")
        return when {
            // ok > 0 при partial — коммитим частичные тайлы (F): сетку
            // семплируем с NaN-дырами, OpenTopoData квоту НЕ тратим.
            ok > 0 -> DemResult.TilesWritten(
                tilesWritten = ok,
                partial = (failed > 0 || ok404 > 0),
            )
            sourceBlocked -> DemResult.Failed(
                lastError.ifEmpty { "Mapterhorn: источник заблокирован (429/403)" },
                tripped = true,
            )
            else -> DemResult.Failed(
                lastError.ifEmpty { "Mapterhorn: ни одного тайла (все 404/ошибки)" },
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
     * Сетка высот семплируется из СКАЧАННЫХ dem/ тайлов через [ElevModel]
     * (единый источник правды, bilinear).
     *
     * @param zoom зум семплирования передаёт вызывающий (N3: [ElevModel.TILE_PX]
     *   приватен, own-констант в провайдере не держим). Обрезается сверху
     *   нативным z13 — Mapterhorn z14 не отдаёт.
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
        // Mapterhorn отдаёт зумы 10..12. Мы сохраняем их как есть.
        // z13 (квадранты z12) на устройстве НЕ генерируется (см. план Фазы 3),
        // поэтому семплируем строго из доступных зумов dem/.
        val sampleZoom = zoom.coerceIn(
            TileStore.DEFAULT_DEM_ZOOMS.first,
            DemRaster.MAPTERHORN_MAX_ZOOM,
        )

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
        }

        val coverage = filled.toFloat() / (n * n)
        DemResult.GridData(n, heights, geometry, sourceId, coverage)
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
     * 429/403 → trip breaker'а с TTL (U3) и null (стоп источника).
     * Сетевая ошибка → 1 ретрай, breaker НЕ трогаем (U3: транзиентный сбой
     * не должен уводить источник в «холод» на часы).
     */
    private suspend fun fetchWebp(z: Int, x: Int, y: Int): Bitmap? {
        var lastNetError: String? = null
        repeat(MAPTERHORN_NET_ATTEMPTS + 1) {
            coroutineContext.ensureActive()
            when (val r = fetchWebpOnce(z, x, y)) {
                is WebpResult.Image -> {
                    // Пауза ≥150 мс даже перед первым запросом: ≤2 параллельных
                    // и 150–250 мс пауза — политика вежливости источника.
                    delay(MAPTERHORN_PAUSE_MS)
                    return r.bitmap
                }
                is WebpResult.RateLimited -> {
                    breaker.trip(
                        SOURCE_ID,
                        System.currentTimeMillis() + DemBreaker.ttlFor429(r.retryAfterSeconds),
                        DemBreaker.Reason.RATE_LIMITED,
                    )
                    Log.w(TAG, "Mapterhorn $z/$x/$y: 429 — breaker TTL " +
                        DemBreaker.ttlFor429(r.retryAfterSeconds) / 1000 + " c")
                    return null
                }
                is WebpResult.Forbidden -> {
                    breaker.trip(
                        SOURCE_ID,
                        System.currentTimeMillis() + DemBreaker.TTL_FORBIDDEN_MS,
                        DemBreaker.Reason.FORBIDDEN,
                    )
                    Log.w(TAG, "Mapterhorn $z/$x/$y: 403 — breaker 24 ч")
                    return null
                }
                is WebpResult.Missing -> return null // 404: нет покрытия — плановый ok404
                is WebpResult.NetError -> lastNetError = r.message
            }
        }
        Log.w(TAG, "Mapterhorn $z/$x/$y: сетевая ошибка — $lastNetError")
        return null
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
            runCatching {
                val conn = (URL("$MAPTERHORN_BASE/$z/$x/$y.webp").openConnection()
                        as HttpURLConnection).apply {
                    connectTimeout = MAPTERHORN_TIMEOUT_MS
                    readTimeout = MAPTERHORN_TIMEOUT_MS
                    setRequestProperty("User-Agent", MapDownloader.USER_AGENT)
                }
                try {
                    when (val code = conn.responseCode) {
                        200 -> {
                            val bytes = conn.getInputStream().use { it.readBytes() }
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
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
                        404 -> WebpResult.Missing
                        403 -> WebpResult.Forbidden
                        429 -> WebpResult.RateLimited(
                            conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull(),
                        )
                        else -> WebpResult.NetError("HTTP $code (z$z/$x/$y)")
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrElse { t ->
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
    }
}