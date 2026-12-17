package com.example.loranav.maps

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.loranav.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Докачка офлайн-региона (rev.4): CoroutineWorker + отдельный FGS dataSync
 * (nav-FGS connectedDevice|location не трогаем).
 *
 * Пайплайн:
 *  1. OSM vector — Kotlin [PmTilesReader] тянет из Protomaps-планеты только
 *     z/x/y региона (датированный иммутабельный URL пинуется в index.json);
 *  2. DEM — per-tile GET с AWS Terrarium (z0–z12), сохраняется как PNG;
 *  3. 🔴2: tile-blobs внутри архива gzip (и tile_compression=gzip, и директории)
 *     — распаковываем сами и храним plain .pbf: MapLibre иначе получит
 *     gzip-поток вместо PBF и молча не рисует слой. Транспортный
 *     Content-Encoding тут не используется — HttpURLConnection не декодирует.
 *  4. 🟠4 abort-on-200: на Range-запрос пришёл 200 — НИКОГДА не стримим тело
 *     (это вся планета, ~80–120 ГБ): закрываем body и рестартуем с нуля.
 *  5. Resume: If-Range: <etag> — 206 = докачка, 200 = билд ротация → рестарт.
 *  6. Установка — только через [TileStore.commitStaging] (атомарно, ready
 *     после валидации magic-bytes).
 *
 * Прогресс: setProgress(Data) → Activity наблюдает WorkInfo → LN.onDownloadProgress.
 */
class MapDownloader(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val store = TileStore(context)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val key = inputData.getString(EXTRA_KEY) ?: return@withContext Result.failure()
        val lat0 = inputData.getDouble(EXTRA_LAT, 0.0)
        val lon0 = inputData.getDouble(EXTRA_LON, 0.0)
        val sizeKm = inputData.getDouble(EXTRA_SIZE_KM, 9.0)
        val planetUrl = inputData.getString(EXTRA_PLANET_URL)
            ?: return@withContext Result.failure()
        val pinnedEtag = inputData.getString(EXTRA_PLANET_ETAG)

        val staging = store.stagingDir(key)
        try {
            setForegroundSafe(progressNotification("Подготовка региона…", 0, 100))

            // 1) Reader планеты: header+root одним Range, дальше tile-диапазоны
            var etag = pinnedEtag
            val reader = PmTilesReader { start, end ->
                val r = fetchRange(planetUrl, start, end, etag, abortOn200 = true)
                r.code
                if (r.code == 206 || r.code == 200 && start == 0L) {
                    r.etag?.let { etag = it }
                    206 to r.body
                } else {
                    // 🟠4: 200 на Range (не на самом первом запросе) — аборт
                    // 🟠4: 200 на Range (не на самом первом запросе) — аборт, тело не читаем
                    throw AbortOn200()
                }
            }
            reader.open()

            // 2) Сетка тайлов региона
            val region = TileStore.Region(
                key = key, lat0 = lat0, lon0 = lon0, sizeKm = sizeKm,
                planetUrl = planetUrl, planetEtag = pinnedEtag,
            )
            val osmTiles = tilesForBbox(lat0, lon0, sizeKm, region.osmZoomRange)
            val demTiles = tilesForBbox(lat0, lon0, sizeKm, region.demZoomRange)
            val total = osmTiles.size + demTiles.size
            var done = 0

            // 3) OSM vector → plain .pbf (🔴2: gunzip tile-blob перед записью)
            for ((z, x, y) in osmTiles) {
                coroutineContext.ensureActive()
                val out = File(staging, "osm/$z/$x/$y.pbf")
                if (out.isFile && out.length() > 0) { done++; continue }
                val ranges = reader.byteRanges(z, x, y) ?: continue // тайла нет в planet
                val raw = reader.readTile(ranges)
                out.parentFile?.mkdirs()
                val tmp = File(out.parentFile, "$y.pbf.part")
                tmp.writeBytes(decompressTileIfNeeded(raw))
                if (!tmp.renameTo(out)) return@withContext Result.retry()
                publish(++done, total, "OSM $z/$x/$y")
            }

            // 4) DEM Terrarium → PNG (per-tile GET, z0–z12)
            for ((z, x, y) in demTiles) {
                coroutineContext.ensureActive()
                val out = File(staging, "dem/$z/$x/$y.png")
                if (TileStore.isPng(out)) { done++; continue }
                val png = fetchTerrarium(z, x, y) ?: run {
                    // Terrarium 404 — океан/нет покрытия: пустой PNG-плейсхолдер
                    // не кладём (MapLibre переживёт 404), просто пропускаем
                    done++; continue
                }
                out.parentFile?.mkdirs()
                out.writeBytes(png)
                publish(++done, total, "DEM $z/$x/$y")
            }
            reader.close()

            // 5) Атомарная установка: валидация → index.json → rename (🟡 rev.4)
            val committed = store.commitStaging(
                staging,
                TileStore.Region(
                    key = key, lat0 = lat0, lon0 = lon0, sizeKm = sizeKm,
                    planetUrl = planetUrl, planetEtag = etag,
                ),
            )
            if (!committed) return@withContext Result.failure()
            setForegroundSafe(progressNotification("Регион готов", total, total))
            Result.success()
        } catch (ce: CancellationException) {
            store.discardStaging(key)
            throw ce
        } catch (a: AbortOn200) {
            // 🟠4: билд ротация/сервер не поддерживает Range — чистим и пробуем заново
            Log.w(TAG, "abort-on-200: рестарт докачки региона $key")
            store.discardStaging(key)
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        } catch (e: Exception) {
            Log.w(TAG, "докачка региона $key прервана: ${e.message}")
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    // ── Сеть ────────────────────────────────────────────────────────────────

    private class AbortOn200 : Exception("Range-запрос получил 200 (🟠4)")

    private data class HttpResult(val code: Int, val body: ByteArray, val etag: String?)

    /**
     * Range-GET с If-Range resume.
     * 206 → докачка; 200 при abortOn200 → [AbortOn200] у вызывающего
     * (тело закрывается ДО чтения — планету не стримим);
     * 200 без abortOn200 → полное тело (первый запрос).
     */
    private fun fetchRange(
        urlStr: String, start: Long, end: Long, etag: String?, abortOn200: Boolean,
    ): HttpResult {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=$start-$end")
            if (etag != null) setRequestProperty("If-Range", etag)
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
        }
        try {
            val code = conn.responseCode
            val body: ByteArray
            if (code == 200 && abortOn200) {
                // 🟠4: тело НЕ читаем — сразу закрываем (это ~80–120 ГБ планеты)
                conn.inputStream.closeQuietly()
                conn.errorStream?.closeQuietly()
                throw AbortOn200()
            }
            body = conn.inputStream.use { it.readBytes() }
            return HttpResult(code, body, conn.getHeaderField("ETag"))
        } finally {
            conn.disconnect()
        }
    }

    /** Terrarium DEM: /terrarium/{z}/{x}/{y}.png; null — 404/нет покрытия. */
    private fun fetchTerrarium(z: Int, x: Int, y: Int): ByteArray? = runCatching {
        val conn = (URL("$TERRARIUM_BASE/$z/$x/$y.png").openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
        }
        try {
            when (conn.responseCode) {
                200 -> conn.inputStream.use { it.readBytes() }
                else -> null
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /**
     * 🔴2: tile_compression=gzip у Protomaps — tile-blob gzip-сжат внутри
     * архива. Распаковываем до записи: на диске лежит plain .pbf,
     * MapLibre получает валидный protobuf без Content-Encoding-магии.
     * Не-gzip данные (старые билды) возвращаются как есть.
     */
    companion object {
        private const val TAG = "MapDownloader"
        private const val TIMEOUT_MS = 30_000
        private const val MAX_RETRIES = 5
        private const val CHANNEL_ID = "map_download"
        private const val NOTIF_ID = 42

        const val EXTRA_KEY = "key"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LON = "lon"
        const val EXTRA_SIZE_KM = "sizeKm"
        const val EXTRA_PLANET_URL = "planetUrl"
        const val EXTRA_PLANET_ETAG = "planetEtag"

        /** AWS Terrarium elevation-tiles (SRTM/3DEP/GMTED2010/ETOPO1). */
        const val TERRARIUM_BASE =
            "https://s3.amazonaws.com/elevation-tiles-prod/terrarium"

        fun isGzip(bytes: ByteArray): Boolean =
            bytes.size >= 2 &&
                (bytes[0].toInt() and 0xFF) == 0x1F && (bytes[1].toInt() and 0xFF) == 0x8B

        fun decompressTileIfNeeded(raw: ByteArray): ByteArray {
            if (!isGzip(raw)) return raw
            return GZIPInputStream(raw.inputStream()).use { it.readBytes() }
        }

        /** Зажать в gzip (для тестов фикстур и симметрии). */
        fun gzipBytes(data: ByteArray): ByteArray {
            val bos = ByteArrayOutputStream()
            GZIPOutputStream(bos).use { it.write(data) }
            return bos.toByteArray()
        }

        /**
         * Тайлы региона: квадрат ±sizeKm/2 вокруг (lat0, lon0) в заданных зумах.
         * Slippy-map формулы (Web Mercator), клампинг к [0, 2^z).
         */
        fun tilesForBbox(lat0: Double, lon0: Double, sizeKm: Double, zooms: IntRange): List<Triple<Int, Int, Int>> {
            val out = ArrayList<Triple<Int, Int, Int>>()
            val halfDeg = sizeKm / 2.0 / 111.0
            val latMin = (lat0 - halfDeg).coerceIn(-85.05, 85.05)
            val latMax = (lat0 + halfDeg).coerceIn(-85.05, 85.05)
            val lonMin = lon0 - halfDeg / Math.cos(Math.toRadians(lat0)).coerceAtLeast(0.01)
            val lonMax = lon0 + halfDeg / Math.cos(Math.toRadians(lat0)).coerceAtLeast(0.01)
            for (z in zooms) {
                val n = 1 shl z
                val x0 = clampLonToTile(lonMin, z, n)
                val x1 = clampLonToTile(lonMax, z, n)
                val y0 = clampLatToTile(latMax, z, n)
                val y1 = clampLatToTile(latMin, z, n)
                for (x in x0..x1) for (y in y0..y1) out.add(Triple(z, x, y))
            }
            return out
        }

        private fun clampLonToTile(lon: Double, z: Int, n: Int): Int =
            ((lon + 180.0) / 360.0 * n).toInt().coerceIn(0, n - 1)

        private fun clampLatToTile(lat: Double, z: Int, n: Int): Int {
            val r = Math.toRadians(lat)
            val f = (1.0 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2.0 * n
            return f.toInt().coerceIn(0, n - 1)
        }

        /**
         * Постановка задачи докачки: enqueueUniqueWork(regionKey) —
         * параллельные докачки одного региона невозможны.
         */
        fun enqueue(
            context: Context,
            key: String, lat: Double, lon: Double, sizeKm: Double,
            planetUrl: String, planetEtag: String? = null,
        ) {
            val data = Data.Builder()
                .putString(EXTRA_KEY, key)
                .putDouble(EXTRA_LAT, lat)
                .putDouble(EXTRA_LON, lon)
                .putDouble(EXTRA_SIZE_KM, sizeKm)
                .putString(EXTRA_PLANET_URL, planetUrl)
                .putString(EXTRA_PLANET_ETAG, planetEtag)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                workName(key),
                ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<MapDownloader>().setInputData(data).build(),
            )
        }

        fun cancel(context: Context, key: String) {
            WorkManager.getInstance(context).cancelUniqueWork(workName(key))
        }

        fun workName(key: String) = "map_download_$key"

        /** Уведомление FGS: тип dataSync (🟡 rev.4 — ForegroundInfo с явным типом). */
        fun progressNotification(text: String, done: Int, total: Int): Notification {
            val nm = notificationManager()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                nm.getNotificationChannel(CHANNEL_ID) == null
            ) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "Офлайн-карты", NotificationManager.IMPORTANCE_LOW,
                    ),
                )
            }
            val pi = PendingIntent.getActivity(
                notificationContext(), 0, Intent(notificationContext(), MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
            return NotificationCompat.Builder(notificationContext(), CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Офлайн-карты")
                .setContentText(text)
                .setProgress(if (total > 0) 100 else 0, if (total > 0) done * 100 / total else 0, total <= 0)
                .setOngoing(true)
                .setContentIntent(pi)
                .build()
        }

        private var appContext: Context? = null
        fun init(context: Context) { appContext = context.applicationContext }
        private fun notificationContext(): Context =
            appContext ?: error("MapDownloader.init() не вызван")

        private fun notificationManager(): NotificationManager =
            notificationContext().getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    private suspend fun publish(done: Int, total: Int, text: String) {
        setProgress(
            Data.Builder()
                .putInt("done", done)
                .putInt("total", total)
                .putString("text", text)
                .build(),
        )
    }

    private suspend fun setForegroundSafe(n: Notification) {
        val fg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // 🟡 rev.4: на API 34+ без явного типа в ForegroundInfo
            // dataSync-FGS не стартует
            ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, n)
        }
        setForeground(fg)
    }


    private fun java.io.InputStream.closeQuietly() {
        runCatching { close() }
    }
}
