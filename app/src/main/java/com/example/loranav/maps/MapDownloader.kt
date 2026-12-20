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
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Докачка офлайн-региона (Block 05, Вариант B): CoroutineWorker + отдельный
 * FGS dataSync (навигационный FGS connectedDevice|location не трогаем).
 *
 * Пайплайн: DEM Terrarium per-tile GET
 *   https://s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png
 * (тайлы 256x256, z = 0..12) для bbox региона; жёсткий предохранитель:
 * > MAX_TILES (250) тайлов - отклоняем загрузку. Установка региона - только
 * через [TileStore.commitStaging] (staging -> commit, атомарно).
 *
 * Прогресс: setProgress(Data) -> Activity наблюдает WorkInfo ->
 * LN.onDownloadProgress(p) (0..100).
 */
class MapDownloader(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val store = TileStore(context)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (!MapsFeature.isEnabled(context)) {
            Log.i(TAG, "feature flag выключен - загрузка отменена")
            return@withContext Result.failure()
        }
        val key = inputData.getString(EXTRA_KEY) ?: return@withContext Result.failure()
        val lat0 = inputData.getDouble(EXTRA_LAT, DEFAULT_LAT)
        val lon0 = inputData.getDouble(EXTRA_LON, DEFAULT_LON)
        val sizeKm = inputData.getDouble(EXTRA_SIZE_KM, DEFAULT_SIZE_KM)
        val zooms = inputData.getInt(EXTRA_ZMIN, 0)..inputData.getInt(EXTRA_ZMAX, 12)

        // Предохранитель: расчётное количество тайлов
        val demTiles = tilesForBbox(lat0, lon0, sizeKm, (zooms.first..zooms.last))
        if (demTiles.size > MAX_TILES) {
            Log.w(TAG, "регион $key отклонён: ${demTiles.size} тайлов > $MAX_TILES")
            return@withContext Result.failure()
        }

        val staging = store.stagingDir(key)
        try {
            setForegroundSafe(progressNotification("Подготовка региона…", 0, demTiles.size))
            val total = demTiles.size
            var done = 0
            for ((z, x, y) in demTiles) {
                coroutineContext.ensureActive()
                val out = File(staging, "dem/$z/$x/$y.png")
                if (TileStore.isPng(out)) { done++; continue }
                val png = fetchTerrarium(z, x, y)
                if (png != null) {
                    out.parentFile?.mkdirs()
                    out.writeBytes(png)
                }
                // Terrarium 404 (океан/нет покрытия) - просто пропускаем
                publish(++done, total)
            }

            val committed = store.commitStaging(
                staging,
                TileStore.Region(
                    key = key, lat0 = lat0, lon0 = lon0, sizeKm = sizeKm,
                    demZoomRange = zooms,
                ),
            )
            if (!committed) return@withContext Result.failure()
            setForegroundSafe(progressNotification("Регион готов", total, total))
            Result.success()
        } catch (ce: CancellationException) {
            store.discardStaging(key)
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "докачка региона $key прервана: ${e.message}")
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    // ── Сеть ────────────────────────────────────────────────────────────────

    /** Terrarium DEM: /terrarium/{z}/{x}/{y}.png; null — 404/нет покрытия. */
    private fun fetchTerrarium(z: Int, x: Int, y: Int): ByteArray? = runCatching {
        val conn = (URL("$TERRARIUM_BASE/$z/$x/$y.png").openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
        }
        try {
            when (conn.responseCode) {
                200 -> conn.getInputStream().use { it.readBytes() }
                else -> null
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private suspend fun publish(done: Int, total: Int) {
        setProgress(
            Data.Builder()
                .putInt("done", done)
                .putInt("total", total)
                .putInt("pct", if (total > 0) done * 100 / total else 0)
                .build(),
        )
    }

    private suspend fun setForegroundSafe(n: Notification) {
        val fg = if (Build.VERSION.SDK_INT >= 34) {
            // API 34+: dataSync-FGS без явного типа не стартует
            ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, n)
        }
        setForeground(fg)
    }

    companion object {
        private const val TAG = "MapDownloader"
        private const val TIMEOUT_MS = 30_000
        private const val MAX_RETRIES = 3
        private const val CHANNEL_ID = "map_download"
        private const val NOTIF_ID = 42

        @Volatile
        private var appContext: Context? = null

        fun init(context: Context) {
            appContext = context.applicationContext
        }

        private fun notificationManager(): NotificationManager =
            appContext().getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        /** Жёсткий предохранитель: не качать больше 250 тайлов за задачу. */
        const val MAX_TILES = 250

        /** Дефолтный регион в UI: Новочеркасск 47.4877, 40.0806, 9x9 км. */
        const val DEFAULT_LAT = 47.4877
        const val DEFAULT_LON = 40.0806
        const val DEFAULT_SIZE_KM = 9.0

        const val EXTRA_KEY = "key"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LON = "lon"
        const val EXTRA_SIZE_KM = "sizeKm"
        const val EXTRA_ZMIN = "zmin"
        const val EXTRA_ZMAX = "zmax"

        /** AWS Terrarium elevation-tiles (SRTM/3DEP/GMTED2010/ETOPO1). */
        const val TERRARIUM_BASE =
            "https://s3.amazonaws.com/elevation-tiles-prod/terrarium"

        /**
         * Тайлы региона: квадрат ±sizeKm/2 вокруг (lat0, lon0) в заданных зумах.
         * Slippy-map формулы (Web Mercator), клампинг к [0, 2^z).
         */
        fun tilesForBbox(
            lat0: Double, lon0: Double, sizeKm: Double, zooms: IntRange,
        ): List<Triple<Int, Int, Int>> {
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
        fun enqueue(context: Context, key: String, lat: Double, lon: Double, sizeKm: Double) {
            val data = Data.Builder()
                .putString(EXTRA_KEY, key)
                .putDouble(EXTRA_LAT, lat)
                .putDouble(EXTRA_LON, lon)
                .putDouble(EXTRA_SIZE_KM, sizeKm)
                .putInt(EXTRA_ZMIN, TileStore.DEFAULT_DEM_ZOOMS.first)
                .putInt(EXTRA_ZMAX, TileStore.DEFAULT_DEM_ZOOMS.last)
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

        /** Отмена ВСЕХ задач скачивания (при выключении флага). */
        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelAllWorkByTag(TAG)
        }

        fun workName(key: String) = "map_download_$key"

        /** Уведомление FGS: тип dataSync (ForegroundInfo с явным типом на API 34+). */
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
                appContext(), 0, Intent(appContext(), MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
            return NotificationCompat.Builder(appContext(), CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Офлайн-карты")
                .setContentText(text)
                .setProgress(if (total > 0) 100 else 0, if (total > 0) done * 100 / total else 0, total <= 0)
                .setOngoing(true)
                .setContentIntent(pi)
                .build()
        }

        private fun appContext(): Context =
            appContext ?: error("MapDownloader.init() не вызван")
    }
}