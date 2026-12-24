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
import androidx.work.workDataOf
import com.example.loranav.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Единый загрузчик офлайн-региона (Block 05): CoroutineWorker + отдельный
 * FGS dataSync (навигационный FGS connectedDevice|location не трогаем).
 *
 * Что качает для региона:
 *  1. DEM Terrarium per-tile GET
 *     https://s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png
 *     (тайлы 256×256, T1.3: z = 10..14) для bbox региона. Это ОБЯЗАТЕЛЬНАЯ
 *     часть: без ни одного тайла регион не считается готовым.
 *  2. (Фаза 2) OSM-вектор из Overpass POST с ротацией зеркал → osm.json.
 *     ОПЦИОНАЛЬНО: при его отсутствии карта работает с рельефом без подложки.
 *  3. (Фаза 4) опционально растр OpenTopoMap z12..15 (топо-слой).
 *
 * Жёсткий предохранитель: > MAX_TILES (250) DEM-тайлов — отклоняем загрузку.
 * Установка региона — только через [TileStore.commitStaging]
 * (staging → commit, атомарно).
 *
 * T0.3: HTTP 404 (океан/нет покрытия) ≠ ошибка. Считаем ok/ok404/failed
 * отдельно; если успешных тайлов НОЛЬ — Result.failure() с сообщением, а не
 * «ГОТОВ ✓». Прогресс публикует не только pct, но и ok/fail/lastError, чтобы
 * #mprog показал причину, а не радужный успех.
 */
class MapDownloader(
    private val context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    private val store = TileStore(context)

    /**
     * Диагностика без logcat (LineageOS может блокировать logd).
     * Пишем каждый шаг загрузки в файл download_debug.log в cacheDir.
     *
     * BUG-6 / FIX-5: делегируем в MapsDebugLog для единообразия с провайдерами.
     * Инициализация sink'а ВЫНЕСЕНА в companion (init()), иначе lazy не
     * срабатывает и провайдеры пишут в пустой sink.
     */
    private fun dlog(msg: String) {
        Log.i(TAG, msg)
        // Делегируем в MapsDebugLog для единообразия.
        MapsDebugLog.log(msg)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        dlog("doWork START")
        if (!MapsFeature.isEnabled(context)) {
            dlog("feature flag disabled — abort")
            return@withContext Result.failure()
        }
        val key = inputData.getString(EXTRA_KEY) ?: return@withContext Result.failure()
        // R5b (D5-фикс): ключ в снимках прогресса (publish/publishError) —
        // UI связывает ошибку с конкретным регионом.
        lastKey = key
        val lat0 = inputData.getDouble(EXTRA_LAT, DEFAULT_LAT)
        val lon0 = inputData.getDouble(EXTRA_LON, DEFAULT_LON)
        val sizeKm = inputData.getDouble(EXTRA_SIZE_KM, DEFAULT_SIZE_KM)
        val zooms = inputData.getInt(EXTRA_ZMIN, TileStore.DEFAULT_DEM_ZOOMS.first)..
            inputData.getInt(EXTRA_ZMAX, TileStore.DEFAULT_DEM_ZOOMS.last)
        val wantTopo = inputData.getBoolean(EXTRA_TOPO, false)
        val osmRetry = inputData.getBoolean(EXTRA_OSM_RETRY, false)
        val normKey = TileStore.Region.normalizeKey(key)
        dlog("params key=$key normKey=$normKey lat=$lat0 lon=$lon0 sizeKm=$sizeKm " +
            "zooms=${zooms.first}..${zooms.last} topo=$wantTopo osmRetry=$osmRetry")

        // Предохранитель: расчётное количество тайлов
        val demTiles = tilesForBbox(lat0, lon0, sizeKm, (zooms.first..zooms.last))
        val tilesByZoom = demTiles.groupingBy { it.first }.eachCount()
        dlog("tilesForBbox total=${demTiles.size} byZoom=$tilesByZoom")
        if (demTiles.size > MAX_TILES) {
            Log.w(TAG, "регион $key отклонён: ${demTiles.size} тайлов > $MAX_TILES")
            publishError("Регион слишком большой: ${demTiles.size} тайлов > $MAX_TILES")
            return@withContext Result.failure()
        }

        val staging = store.stagingDir(key)

        // P3: единственный повтор OSM для уже готового региона. Не скачиваем
        // DEM заново и не создаём второй OSM-путь: переносим готовый каталог
        // обратно в staging и один раз вызываем существующий fetchOsm ниже.
        if (osmRetry) {
            val committed = store.region(key)
            val source = committed?.let { store.resolveTilesDir(it.key) }
            /* PHYS-фикс (24.12): гейт P3 должен ЗЕРКАЛИТЬ shouldRetryMissingOsm
               (MainActivity фильтрует кандидатов по нему). Раньше здесь стояло
               «пропустить при committed.hasOsm» — регион с osm.json, но БЕЗ
               osm_index.json отбрасывался уже внутри Worker'а: «P3 OSM retry
               пропущен: suitable committed region not found», индекс не
               достраивался, streets не рисовались. Теперь кандидат = готовый
               регион с DEM, которому нужен OSM ИЛИ индекс. */
            val needsOsmWork = committed != null && (!committed.hasOsm || !committed.hasOsmIndex)
            if (committed == null || source == null || !committed.ready ||
                !committed.hasDemAny || !needsOsmWork
            ) {
                dlog("P3 OSM retry пропущен: suitable committed region not found " +
                    "(ready=${committed?.ready} hasOsm=${committed?.hasOsm} hasOsmIndex=${committed?.hasOsmIndex})")
                return@withContext Result.success()
            }
            runCatching { source.copyRecursively(staging, overwrite = true) }
                .onFailure { dlog("P3 OSM retry: staging copy failed: ${it.message}") }
            val osmOk = runCatching { fetchOsm(staging, lat0, lon0, sizeKm) }.getOrElse {
                dlog("P3 OSM retry: fetchOsm exception: ${it.message}")
                false
            }
            /* PHYS-фикс (24.12, полевой провал): P3-повтор OSM качал osm.json,
               но НЕ строил osm_index.json — главный путь (выше) его строит.
               commitStaging записал hasOsmIndex=false, WebView получал 404 на
               /osm_index/ и не рисовал векторный оверлей («OSM не загружается»)
               при фактически скачанных 9.8 МБ osm.json. Строим индекс здесь же —
               тот же код, что и в основном пути. */
            if (osmOk) {
                runCatching {
                    val osmJson = JSONObject(File(staging, "osm.json").readText())
                    val index = OsmIndexBuilder.buildOsmIndex(osmJson, lat0, lon0, sizeKm)
                    File(staging, "osm_index.json").writeText(index.toString())
                }.onFailure { t ->
                    dlog("P3 OSM retry: osm_index билдер упал (${t.message})")
                }
            }
            val accepted = store.commitStaging(
                staging,
                committed,
            )
            publish(demTiles.size, demTiles.size, ok = 0, ok404 = 0, failed = 0, lastError = "")
            dlog("P3 OSM retry: osmOk=$osmOk accepted=$accepted")
            return@withContext if (accepted) Result.success() else Result.failure()
        }

        var ok = 0
        var ok404 = 0
        var failed = 0
        var lastError = ""
        // N8: ветка demOnlyRegion УБРАНА — DEM всегда идёт через цепочку
        // провайдеров (Mapterhorn → OpenTopoData). TERRARIUM_MIRRORS/fetchTerrarium
        // сохранены как резерв и в активной цепочке не участвуют.
        val mapterhorn = MapterhornDemProvider(context)
        val opentopodata = OpenTopoDataDemProvider(context)
        try {
            // ── DEM: цепочка Mapterhorn → OpenTopoData ─────────────────────
            // Fallback решается ТОЛЬКО при ok==0: частичный Mapterhorn
            // коммитится как есть, дневную квоту OpenTopoData не тратим (F).
            setForegroundSafe(progressNotification("Загрузка DEM (Mapterhorn)…", 0, demTiles.size))
            val tilesResult = runCatching {
                mapterhorn.fetchTiles(staging, lat0, lon0, sizeKm)
            }.getOrElse { t ->
                DemResult.Failed("Mapterhorn: исключение ${t.message ?: t.javaClass.simpleName}")
            }

            var grid: DemResult.GridData? = null
            var demSourceId = ""
            var demHasRaster = false

            when (tilesResult) {
                is DemResult.TilesWritten -> {
                    ok = tilesResult.tilesWritten
                    // BUG-6 FIX: брать честные счётчики из результата провайдера.
                    ok404 = tilesResult.ok404
                    failed = tilesResult.failed
                    demHasRaster = true
                    demSourceId = MapterhornDemProvider.SOURCE_ID
                    // N3: сетка семплируется из скачанных dem/ через ElevModel;
                    // зум передаётся ЯВНО (последний зум региона; провайдер
                    // обрежет его сверху нативным z13 Mapterhorn).
                    MapterhornDemProvider.stagingRootForSampling = staging
                    grid = runCatching {
                        mapterhorn.sampleGrid(lat0, lon0, sizeKm, zooms.last)
                    }.getOrElse {
                        Log.w(TAG, "sampleGrid(Mapterhorn) исключение: ${it.message}", it)
                        null
                    }
                }
                is DemResult.Failed -> {
                    lastError = tilesResult.reason
                    // BUG-6 FIX: брать честные счётчики из результата провайдера.
                    ok404 = tilesResult.ok404
                    failed = tilesResult.failed
                    dlog("Mapterhorn failed: ${tilesResult.reason} (tripped=${tilesResult.tripped}) → OpenTopoData")
                    // BUG-3 FIX: fallback ВСЕГДА при ok==0 (DemResult.Failed).
                    // Раньше была гейт-проверка if (!tilesResult.tripped), которая
                    // пропускала fallback при блокировке Mapterhorn. Это нарушало
                    // SPEC A/D: OpenTopoData имеет свой breaker/бюджет и НЕ должен
                    // блокироваться чужим breaker'ом. Теперь fallback вызывается
                    // при ЛЮБОМ Failed (tripped=true/false).
                    if (shouldFallbackToOpenTopoData(tilesResult)) {
                        Log.i(TAG, "цепочка DEM: Mapterhorn не отдал тайлы → OpenTopoData")
                        setForegroundSafe(progressNotification("Загрузка DEM (OpenTopoData)…", 0, 0))
                        grid = runCatching {
                            opentopodata.sampleGrid(lat0, lon0, sizeKm, DEM_GRID_ZOOM)
                        }.getOrElse {
                            Log.w(TAG, "sampleGrid(OpenTopoData) исключение: ${it.message}", it)
                            null
                        }
                        if (grid != null) {
                            demSourceId = OpenTopoDataDemProvider.SOURCE_ID
                            dlog("OpenTopoData fallback: coverage=" +
                                "${(grid.coverage * 100).toInt()}% source=${grid.sourceId}")
                        } else {
                            dlog("OpenTopoData fallback: сетка не получена")
                            // Честный бейдж: объединяем причину Mapterhorn и отсутствие fallback.
                            lastError = "Mapterhorn: ${tilesResult.reason}; OpenTopoData: сетка не получена"
                        }
                    } else {
                        dlog("Mapterhorn failed, но fallback НЕ вызван (shouldFallback=false)")
                    }
                }
                else -> Unit
            }

            // Коммит dem_grid: только при покрытии ≥25% (иначе честный провал).
            val hasDem = grid != null && grid.coverage >= MIN_GRID_COVERAGE
            if (hasDem && grid != null) {
                ElevEncoder.encodeGridV2(
                    grid.heights, grid.geometry, demSourceId, store.stagingDemGridFile(key),
                )
                dlog("dem_grid v2: source=$demSourceId coverage=" +
                    "${(grid.coverage * 100).toInt()}% (${store.stagingDemGridFile(key).length()} Б)")
            } else if (grid != null) {
                dlog("покрытие сетки ${(grid.coverage * 100).toInt()}% < " +
                    "${(MIN_GRID_COVERAGE * 100).toInt()}% — dem_grid не коммитим")
            }
            if (!hasDem && !demHasRaster) {
                Log.w(TAG, "регион $key: DEM не получен (${lastError.ifEmpty { "нет покрытия" }})")
            }
            publish(
                done = if (demHasRaster) ok else 0,
                total = demTiles.size, ok = ok, ok404 = ok404,
                failed = failed, lastError = lastError,
            )

            // Фаза 2: OSM-вектор — опциональная часть региона.
            val osmOk = runCatching { fetchOsm(staging, lat0, lon0, sizeKm) }.getOrElse {
                Log.w(TAG, "fetchOsm исключение: ${it.message}")
                false
            }
            Log.i(TAG, "регион $key: osm.json ${if (osmOk) "получен" else "не получен (рельеф без подложки)"}")
            dlog("osmOk=$osmOk")

            // Фаза 7: пространственный индекс для векторного оверлея (опциональный
            // post-step). Строится ТОЛЬКО при osmOk=true (экономия I/O/CPU при
            // сбоях Overpass); при падении регион коммитится без индекса —
            // WebView fallback-ится на растровый путь (docs/UNDERLAY_SPEC.md E).
            val indexOk = if (osmOk) {
                runCatching {
                    val osmJson = JSONObject(File(staging, "osm.json").readText())
                    val index = OsmIndexBuilder.buildOsmIndex(osmJson, lat0, lon0, sizeKm)
                    File(staging, "osm_index.json").writeText(index.toString())
                }.getOrElse { t ->
                    Log.w(TAG, "OsmIndexBuilder failed: ${t.message}")
                    dlog("osm_index: билдер упал (${t.message}) — регион без векторного индекса")
                    false
                }
            } else false
            dlog("osmIndexOk=$indexOk")

            // Фаза 4: опциональный растр OpenTopoMap.
            if (wantTopo) {
                fetchTopo(staging, lat0, lon0, sizeKm, key)
            }
            val hasTopo = File(staging, "topo").isDirectory &&
                File(staging, "topo").walkTopDown().any { it.isFile && it.length() > 0 }
            if (!hasDem && !demHasRaster && !osmOk && !hasTopo) {
                publishError("Нет ни DEM, ни OSM/топо: сохранить регион нечего")
                store.discardStaging(key)
                return@withContext Result.failure()
            }

            val committed = store.commitStaging(
                staging,
                TileStore.Region(
                    key = key, lat0 = lat0, lon0 = lon0, sizeKm = sizeKm,
                    demZoomRange = zooms,
                    hasDem = hasDem,
                    hasDemAny = hasDem || demHasRaster,
                ),
            )
            dlog("commitStaging returned: $committed")
            if (!committed) {
                publishError("Регион не принят хранилищем (валидация не прошла)")
                return@withContext Result.failure()
            }
            setForegroundSafe(progressNotification("Регион готов", demTiles.size, demTiles.size))
            publish(demTiles.size, demTiles.size, ok, ok404, failed, lastError)
            Result.success()
        } catch (ce: CancellationException) {
            store.discardStaging(key)
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "докачка региона $key прервана: ${e.message}")
            /* R5c (H4-фикс, D5): publishError С КЛЮЧОМ региона (UI печатает
               «регион <key>: …» и не путает задачи разных ключей), а
               Result.failure несёт причину в workData — наблюдатель
               (MainActivity) прокинет её в LN.onDownloadProgress как p.error
               вместо безликого «задача упала». */
            val reason = e.message ?: e.javaClass.simpleName
            publishError("регион $key: $reason")
            if (runAttemptCount < MAX_RETRIES) Result.retry()
            else Result.failure(workDataOf("error" to reason, "key" to key))
        }
    }

    // ── Сеть: DEM ───────────────────────────────────────────────────────────

    private sealed interface TileFetch {
        class Data(val bytes: ByteArray) : TileFetch
        /** 404 / нет покрытия — плановый пропуск, не ошибка. */
        object Missing : TileFetch
        /**
         * Сетевая ошибка / таймаут / 5xx.
         * @param network true — ошибка ТРАНСПОРТНАЯ (IOException/TLS-reset),
         *   имеет смысл ретрай и другое зеркало; false — HTTP-код ответа.
         */
        class Error(val message: String, val network: Boolean = true) : TileFetch
    }

    /**
     * Terrarium DEM: /terrarium/{z}/{x}/{y}.png.
     * T0.3: 404 отличается от IOException/timeout/5xx.
     *
     * Ротация [TERRARIUM_MIRRORS] + ретраи: раньше один и тот же хост
     * дёргался один раз, и при сетевом сбое (например TLS-reset на всех
     * тайлах) регион проваливался окончательно с «DEM не скачан» и
     * «ОШИБКА ЗАГРУЗКИ: … задача упала» в #mprog. Теперь на тайл даётся
     * несколько попыток по обоим хостам; HTTP-коды (404/5xx) ретраю НЕ
     * подлежат — они не сетевые.
     */
    private suspend fun fetchTerrarium(z: Int, x: Int, y: Int): TileFetch {
        var lastNetError: String? = null
        for (mirror in TERRARIUM_MIRRORS) {
            for (attempt in 0..TILE_NET_ATTEMPTS) {
                when (val r = fetchTerrariumOnce(mirror, z, x, y)) {
                    is TileFetch.Data -> return r
                    // 404 = нет покрытия на этом хосте: пробуем следующийmirror
                    TileFetch.Missing -> { /* next mirror */ }
                    is TileFetch.Error -> {
                        if (!r.network) return r // HTTP 5xx — ретрай не поможет
                        lastNetError = r.message
                        if (attempt < TILE_NET_ATTEMPTS) {
                            // Короткая пауза: сброс соединения обычно кратковременный.
                            kotlinx.coroutines.delay(TILE_RETRY_BACKOFF_MS * (attempt + 1))
                        }
                    }
                }
            }
        }
        return TileFetch.Error(
            (lastNetError ?: "terrarium z$z/$x/$y") + " — оба зеркала недоступны",
        )
    }

    /**
     * Одна попытка GET тайла с одного хоста.
     * @param network true, если ошибка СЕТЕВАЯ (IOException/TLS/timeout) —
     *   подлежит ретраю и ротации зеркала; false — HTTP-код ответа.
     */
    private fun fetchTerrariumOnce(base: String, z: Int, x: Int, y: Int): TileFetch = runCatching {
        val conn = (URL("$base/$z/$x/$y.png").openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            when (val code = conn.responseCode) {
                200 -> TileFetch.Data(conn.getInputStream().use { it.readBytes() })
                404 -> TileFetch.Missing
                else -> TileFetch.Error("terrarium z$z/$x/$y: HTTP $code", network = false)
            }
        } finally {
            conn.disconnect()
        }
    }.getOrElse { t ->
        TileFetch.Error(
            "terrarium z$z/$x/$y: ${t.message ?: t.javaClass.simpleName}",
            network = true,
        )
    }

    // ── Сеть: OSM (Overpass) — Фаза 2.1 ─────────────────────────────────────

    /**
     * Векторные данные OSM для bbox региона. POST с ротацией зеркал при
     * 429/504/timeout, backoff, timeout 60 с. Результат — filesDir/maps/<key>/osm.json.
     *
     * @return true, если JSON получен и записан.
     */
    private suspend fun fetchOsm(staging: File, lat0: Double, lon0: Double, sizeKm: Double): Boolean {
        // N7: дедуп — та же чистая реализация, что и публичная overpassQuery().
        val query = MapDownloader.overpassQueryPure(lat0, lon0, sizeKm)
        var attempt = 0
        var delayMs = OVERPASS_BACKOFF_MS
        while (attempt < OSM_MIRRORS.size) {
            coroutineContext.ensureActive()
            val mirror = OSM_MIRRORS[attempt]
            val body = runCatching {
                val conn = (URL(mirror).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = OVERPASS_TIMEOUT_MS
                    readTimeout = OVERPASS_TIMEOUT_MS
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                try {
                    conn.getOutputStream().use { it.write(query.toByteArray(Charsets.UTF_8)) }
                    when (val code = conn.responseCode) {
                        200 -> conn.getInputStream().use { it.readBytes() }
                        429, 502, 503, 504 -> null // ротация зеркала
                        else -> {
                            Log.w(TAG, "overpass $mirror: HTTP $code")
                            null
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrElse { t ->
                Log.w(TAG, "overpass $mirror: ${t.message ?: t.javaClass.simpleName}")
                null
            }
            if (body != null && body.isNotEmpty()) {
                // Валидация: Overpass иногда отвечает HTTP 200, но телом —
                // HTML-страница ошибки («runtime error … No such file», rate-limit
                // пролог и т.п.). Раньше такой мусор сохранялся как osm.json →
                // JS парсил его как OSM и получал osm.elements=0 (подложка пустая,
                // карта без зданий/дорог). Проверяем, что это именно JSON-ответ
                // Overpass (начинается с '{' и содержит "elements"); иначе —
                // считаем зеркало сбойным и ротируем на следующее.
                val text = body.toString(Charsets.UTF_8).trimStart()
                if (text.startsWith("{") && text.contains("\"elements\"")) {
                    runCatching {
                        staging.mkdirs()
                        File(staging, "osm.json").writeBytes(body)
                    }
                    return true
                }
                Log.w(TAG, "overpass $mirror: не-JSON ответ (похоже на ошибку сервера) — ротирую")
            }
            attempt++
            if (delayMs > 0) kotlinx.coroutines.delay(delayMs)
            delayMs = minOf(delayMs * 2, OVERPASS_BACKOFF_MS * 4)
        }
        return false
    }

    // ── Сеть: OpenTopoMap (Фаза 4.1) — опционально ──────────────────────────

    /**
     * Растр OpenTopoMap z12..15 с жёстким троттлингом ≤1 req/s
     * (политика проекта: не больше 1 запроса в секунду).
     * ВАЖНО: тайлы tile.openstreetmap.org НЕ качаются (bulk/offline запрещён).
     */
    private suspend fun fetchTopo(
        staging: File, lat0: Double, lon0: Double, sizeKm: Double, key: String,
    ) {
        val zooms = TileStore.DEFAULT_TOPO_ZOOMS
        val tiles = tilesForBbox(lat0, lon0, sizeKm, zooms)
        // Растр на все зумы был бы в разы тяжелее DEM: берём два средних зума.
        val subset = tiles.filter { it.first >= TOPO_ZMIN && it.first <= TOPO_ZMAX }
        if (subset.isEmpty() || subset.size > MAX_TOPO_TILES) {
            Log.i(TAG, "topo для $key пропущен: ${subset.size} тайлов")
            return
        }
        var done = 0
        var okTopo = 0
        // Ротация a/b/c: live-проверка показала HTTP 000 (TLS/timeout) на всех
        // трёх хостах — деградируем ЧЕСТНО: если все зеркала недоступны,
        // publishError сообщает «топо-слой недоступен», регион НЕ блокируется.
        var mirrorIdx = 0
        for ((z, x, y) in subset) {
            coroutineContext.ensureActive()
            val out = File(staging, "topo/$z/$x/$y.png")
            if (!TileStore.isPng(out)) {
                var bytes: ByteArray? = null
                for (attempt in TOPO_MIRRORS.indices) {
                    val mirror = TOPO_MIRRORS[(mirrorIdx + attempt) % TOPO_MIRRORS.size]
                    bytes = runCatching {
                        val conn = (URL("$mirror/$z/$x/$y.png").openConnection() as HttpURLConnection).apply {
                            connectTimeout = TIMEOUT_MS
                            readTimeout = TIMEOUT_MS
                            setRequestProperty("User-Agent", USER_AGENT)
                        }
                        try {
                            if (conn.responseCode == 200) conn.getInputStream().use { it.readBytes() } else null
                        } finally {
                            conn.disconnect()
                        }
                    }.getOrNull()
                    if (bytes != null) { mirrorIdx = (mirrorIdx + attempt) % TOPO_MIRRORS.size; break }
                }
                if (bytes != null) {
                    out.parentFile?.mkdirs()
                    out.writeBytes(bytes)
                    okTopo++
                }
            } else {
                okTopo++ // уже скачан ранее — не считаем ошибкой
            }
            done++
            publish(done, subset.size, okTopo, 0, 0, "")
            // ≤1 req/s: пауза между запросами (политика OpenTopoMap)
            kotlinx.coroutines.delay(TOPO_THROTTLE_MS)
        }
        if (okTopo == 0) {
            // Честная деградация: топо-слой недоступен, но регион остаётся
            // валидным (DEM/OSM независимы от топо).
            publishError("Топо-слой недоступен (все зеркала OpenTopoMap) — регион сохранён без топо")
            dlog("topo: 0 из ${subset.size} тайлов — все зеркала недоступны")
        }
    }

    // ── Сеть: DEM через Open-Meteo Elevation API ─────────────────────────

    /**
     * ВЕТКА enabled=false: Open-Meteo исключён из активной цепочки (429 daily
     * на реальных объёмах). Логика сохранена как резерв для отладки; в doWork()
     * НЕ вызывается — DEM идёт через Mapterhorn → OpenTopoData.
     */
    @Suppress("unused")
    private suspend fun downloadDem(
        key: String,
        lat0: Double,
        lon0: Double,
        sizeKm: Double,
    ): Boolean {
        val halfSizeKm = sizeKm / 2
        val k = 111320.0 * Math.cos(Math.toRadians(lat0))
        val dLa = halfSizeKm * 1000 / 110540
        val dLo = halfSizeKm * 1000 / k

        val grid = DEM_GRID
        val latitudes = mutableListOf<Double>()
        val longitudes = mutableListOf<Double>()

        for (j in 0 until grid) {
            for (i in 0 until grid) {
                val lat = lat0 + (-dLa + j * 2 * dLa / (grid - 1))
                val lon = lon0 + (-dLo + i * 2 * dLo / (grid - 1))
                latitudes.add(lat)
                longitudes.add(lon)
            }
        }

        val heights = FloatArray(grid * grid) { Float.NaN }
        var totalLoaded = 0
        val batchSize = DEM_BATCH_SIZE
        val batches = latitudes.indices.chunked(batchSize)

        dlog("DEM: $grid×$grid = ${latitudes.size} points, ${batches.size} batches")

        var rateLimited = false
        for ((batchIndex, batch) in batches.withIndex()) {
            coroutineContext.ensureActive()
            val batchLats = batch.map { latitudes[it] }
            val batchLons = batch.map { longitudes[it] }

            // Ретрай при 429 (до 3 попыток с паузами 10/20/30 сек)
            var batchHeights: FloatArray? = null
            for (attempt in 0..2) {
                batchHeights = fetchElevationBatch(batchLats, batchLons)
                if (batchHeights != null) break
                if (attempt < 2) {
                    val backoff = 10_000L * (attempt + 1)
                    dlog("  batch ${batchIndex + 1}: retry $attempt in ${backoff}ms")
                    delay(backoff)
                }
            }

            if (batchHeights != null) {
                for ((idx, h) in batchHeights.withIndex()) {
                    heights[batch[idx]] = h
                }
                totalLoaded += batch.size
                publish(totalLoaded, latitudes.size, totalLoaded, 0, 0, "")
            } else {
                // После исчерпания ретраев не знаю — 429 (дневной лимит)
                // или сеть. Отличаю по логу: если последняя ошибка была
                // 429, дальше нет смысла — API забанен до завтра.
                if (lastElevationWas429) {
                    rateLimited = true
                    dlog("  batch ${batchIndex + 1}: API rate-limited — останавливаюсь")
                    break
                }
            }

            // Пауза между батчами
            if (batchIndex < batches.lastIndex) {
                delay(DEM_RATE_LIMIT_MS)
            }
        }

        if (rateLimited) {
            publishError("Дневной лимит Open-Meteo исчерпан — повторите завтра")
            dlog("DEM: rate-limited, $totalLoaded/${latitudes.size} точек уже есть")
        }

        val successRate = totalLoaded.toFloat() / latitudes.size
        dlog("DEM done: $totalLoaded/${latitudes.size} (${(successRate * 100).toInt()}%)")

        if (successRate < 0.25f) {
            publishError("DEM загружен только ${(successRate * 100).toInt()}% — API недоступен")
            return false
        }

        val stagingFile = store.stagingDemGridFile(key)
        ElevEncoder.encodeToBinary(heights, grid, grid, stagingFile)
        dlog("DEM saved: ${stagingFile.absolutePath} (${stagingFile.length()} bytes)")
        return true
    }

    /**
     * POST-запрос к Open-Meteo Elevation API (макс 100 точек).
     * @return FloatArray высот или null при ошибке/429.
     */
    @Suppress("unused")
    private suspend fun fetchElevationBatch(
        latitudes: List<Double>,
        longitudes: List<Double>,
    ): FloatArray? {
        val logFile = java.io.File(context.cacheDir, "download_debug.log")
        return withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val url = URL(DEM_API_URL)
                connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("User-Agent", USER_AGENT)
                    connectTimeout = 30000
                    readTimeout = 60000
                }

                val latArray = JSONArray().apply { latitudes.forEach { put(it) } }
                val lonArray = JSONArray().apply { longitudes.forEach { put(it) } }
                val json = JSONObject().apply {
                    put("latitude", latArray)
                    put("longitude", lonArray)
                }

                connection.outputStream.use { out ->
                    out.write(json.toString().toByteArray(Charsets.UTF_8))
                }

                val responseCode = connection.responseCode
                if (responseCode != 200) {
                    runCatching { logFile.appendText("  POST: HTTP $responseCode\n") }
                    lastElevationWas429 = responseCode == 429
                    return@withContext null
                }
                lastElevationWas429 = false

                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val responseJson = JSONObject(body)
                if (!responseJson.has("elevation")) {
                    runCatching { logFile.appendText("  POST: no elevation field\n") }
                    return@withContext null
                }

                val elevArray = responseJson.getJSONArray("elevation")
                FloatArray(elevArray.length()) { i -> elevArray.optDouble(i, Double.NaN).toFloat() }
            } catch (e: Exception) {
                runCatching { logFile.appendText("  POST EXCEPTION: ${e.message}\n") }
                null
            } finally {
                connection?.disconnect()
            }
        }
    }

    // ── Прогресс / FGS ──────────────────────────────────────────────────────

    private suspend fun publish(done: Int, total: Int, ok: Int, ok404: Int, failed: Int, lastError: String) {
        // N6: снимок последнего УСПЕШНОГО прогресса — publishError НЕ обнуляет
        // done/total/pct, а добавляет только error. Иначе UI показывал бы
        // «прогресс: 0%» после частичного сбоя, хотя тайлы уже скачаны.
        lastDone = done
        lastTotal = total
        lastPct = if (total > 0) done * 100 / total else 0
        lastOk = ok
        lastOk404 = ok404
        lastFail = failed
        setProgress(
            Data.Builder()
                .putInt("done", done)
                .putInt("total", total)
                .putInt("pct", lastPct)
                .putInt("ok", ok)
                .putInt("ok404", ok404)
                .putInt("fail", failed)
                .putString("error", lastError)
                /* R5b (D5-фикс): ключ региона в каждом снимке прогресса —
                   UI печатает «регион <key>: …» и не перекрывает статус
                   готового региона ошибкой ДРУГОЙ задачи докачки. */
                .putString("key", lastKey)
                .build(),
        )
    }

    private suspend fun publishError(msg: String) {
        // N6: сохраняем последний снимок прогресса, добавляем ТОЛЬКО error.
        setProgress(
            Data.Builder()
                .putInt("done", lastDone)
                .putInt("total", lastTotal)
                .putInt("pct", lastPct)
                .putInt("ok", lastOk)
                .putInt("ok404", lastOk404)
                .putInt("fail", lastFail)
                .putString("error", msg)
                .putString("key", lastKey)
                .build(),
        )
    }

    // N6: @Volatile снимок последнего publish() — переживает publishError.
    @Volatile private var lastDone = 0
    @Volatile private var lastTotal = 0
    @Volatile private var lastPct = 0
    @Volatile private var lastOk = 0
    @Volatile private var lastOk404 = 0
    @Volatile private var lastFail = 0

    // R5b (D5-фикс): ключ региона текущей задачи — в каждом снимке прогресса,
    // чтобы UI мог связать ошибку с конкретным регионом (а не с «последней
    // задачей» вообще) и не перекрывать статус готового региона.
    @Volatile private var lastKey: String? = null

    /**
     * setForeground с деградацией: на Android 15 (API 35) старт dataSync-FGS
     * из Worker может быть запрещён (ForegroundServiceStartNotAllowedException,
     * приложение в фоне / ограниченное состояние). Тогда продолжаем как
     * ОБЫЧНЫЙ worker — прогресс всё равно уходит через setProgress →
     * WorkInfo → LN.onDownloadProgress.
     */
    private suspend fun setForegroundSafe(n: Notification) {
        val fg = if (Build.VERSION.SDK_INT >= 34) {
            // API 34+: dataSync-FGS без явного типа не стартует
            ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIF_ID, n)
        }
        runCatching { setForeground(fg) }.onFailure { t ->
            // ForegroundServiceStartNotAllowedException (API 31+, реально на
            // Android 15 при ограниченном состоянии приложения). Прямой
            // класс не импортируем (минSdk 26) — сравниваем по имени.
            val forbidden = t.javaClass.name.contains("ForegroundServiceStartNotAllowed") ||
                t.message?.contains("ForegroundServiceStartNotAllowed") == true
            if (forbidden) {
                Log.w(TAG, "FGS dataSync запрещён (Android 15) — продолжаем обычным worker")
            } else {
                Log.w(TAG, "setForeground не удался: ${t.message}")
            }
        }
    }

    companion object {
        private const val TAG = "MapDownloader"

        /**
         * T1.4: публичный тег ВСЕХ задач докачки — по нему Activity
         * подписывается на прогресс ЛЮБОГО региона одним
         * getWorkInfosByTagFlow(MapDownloader.TAG_PUBLIC).
         */
        const val TAG_PUBLIC = "map_download"
        private const val TIMEOUT_MS = 30_000

        /**
         * Ретраи СЕТЕВОГО сбоя на один тайл (по каждому зеркалу отдельно):
         * 0 → всего 2 попытки на зеркало (первая + один повтор). TLS-reset
         * обычно кратковременный, поэтому пауза короткая и линейная.
         */
        private const val TILE_NET_ATTEMPTS = 1
        private const val TILE_RETRY_BACKOFF_MS = 700L
        private const val MAX_RETRIES = 3
        private const val CHANNEL_ID = "map_download"
        private const val NOTIF_ID = 42

        /** Overpass: timeout 60 с на зеркало. */
        private const val OVERPASS_TIMEOUT_MS = 60_000
        private const val OVERPASS_BACKOFF_MS = 2_000L

        /**
         * T0.2/T2.1 + N7: зеркала Overpass — ротация при 429/504/timeout.
         * overpass-api.de ПЕРВЫЙ: live-проверка показала 200 + валидный JSON
         * с User-Agent (406 без UA — fetchOsm его ставит). kumi/private.coffee
         * восстановлены и остались в ротации.
         */
        val OSM_MIRRORS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            // Фаза 7 (поле 24.12): kumi+private.coffee вернули 504, mail.ru
            // ответил 200 за ~5 с — добавлен в хвост ротации как рабочий резерв.
            "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
        )

        /** T0.2: список эндпоинтов для кнопки «Диагностика» (JS делает HEAD/GET). */
        val DIAG_TARGETS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://a.tile.opentopomap.org/12/2503/1266.png",
        )

        /**
         * Публичная точка доступа к OverpassQL для тестов (без Worker-контекста).
         * N7: дедуп — делегирует [overpassQueryPure] (единственная строка
         * запроса); buildOverpassQuery УДАЛЁН как дубль.
         */
        fun overpassQuery(lat0: Double, lon0: Double, sizeKm: Double): String =
            overpassQueryPure(lat0, lon0, sizeKm)

        /**
         * ЧИСТАЯ реализация OverpassQL (N7: единственный источник правды;
         * [overpassQuery] и [fetchOsm] используют ЭТУ же функцию).
         *
         * 1000×-фикс (отдельный коммит, прод-баг): раньше halfLat/halfLon
         * считались как `sizeKm/2/(км-или-м-per-grad)` — смешение единиц
         * давало полуось ≈6 МЕТРОВ вместо 4.5 КМ (bbox в 1000× меньше
         * региона → osm.json почти пустой). Теперь ВСЕ расстояния в МЕТРАХ:
         *   halfLat = (sizeKm*1000)/2 / 110540   [м/град широты]
         *   halfLon = (sizeKm*1000)/2 / (111320·cos(toRadians(lat0)))
         * U1: cos ТОЛЬКО в радианах (cos(47.4877 as rad) = −0.93455 —
         * инвертирует знак долготы).
         */
        internal fun overpassQueryPure(lat0: Double, lon0: Double, sizeKm: Double): String {
            val mPerDegLon = (111_320.0 * Math.cos(Math.toRadians(lat0))).coerceAtLeast(1.0)
            val halfM = sizeKm * 1000.0 / 2.0
            val halfLat = halfM / 110_540.0
            val halfLon = halfM / mPerDegLon
            val bbox = "%.5f,%.5f,%.5f,%.5f".format(
                Locale.ROOT, lat0 - halfLat, lon0 - halfLon, lat0 + halfLat, lon0 + halfLon,
            )
            return "[out:json][timeout:120];(" +
                "way[\"highway\"][\"highway\"!~\"footway|path|steps|cycleway|pedestrian|corridor\"]($bbox);" +
                "way[\"building\"]($bbox);" +
                "way[\"natural\"~\"water|wood|scrub|heath|bare_rock|scree|wetland\"]($bbox);" +
                "way[\"landuse\"]($bbox);" +
                "way[\"waterway\"~\"river|stream|canal\"]($bbox);" +
                "way[\"leisure\"~\"park|pitch|garden\"]($bbox);" +
                "relation[\"natural\"~\"water|wood\"]($bbox);" +
                "relation[\"landuse\"=\"forest\"]($bbox);" +
                "node[\"place\"]($bbox);" +
                ");out geom;"
        }

        /**
         * D1: нативный аналог правила покрытия региона (parity с regionCovers
         * в bridge.js). Регион ПОКРЫВАЕТ точку, если точка попадает в его bbox
         * с допуском 1 км:
         *   |lat − lat0| ≤ (sizeKm/2 + 1) / 110.54
         *   |lon − lon0| ≤ (sizeKm/2 + 1) / (111.32·cos(lat))
         * Никаких порогов «по центру» (0.25°/0.5°): точка в 10 км за границей
         * чужой регион НЕ покрывает (критерий приёмки F).
         */
        fun regionCovers(
            regionLat0: Double,
            regionLon0: Double,
            sizeKm: Double,
            lat: Double,
            lon: Double,
        ): Boolean {
            val tolLat = (sizeKm / 2.0 + 1.0) / 110.54
            val mPerDegLon = Math.max(1.0, 111.32 * Math.cos(Math.toRadians(lat)))
            val tolLon = (sizeKm / 2.0 + 1.0) / mPerDegLon
            return Math.abs(lat - regionLat0) <= tolLat &&
                Math.abs(lon - regionLon0) <= tolLon
        }

        const val USER_AGENT = "LoRaNavigator/0.1 (offline maps)"

        /** OpenTopoMap: растр, z12..15, ≤1 req/s (Фаза 4). Ротация a/b/c. */
        val TOPO_MIRRORS = listOf(
            "https://a.tile.opentopomap.org",
            "https://b.tile.opentopomap.org",
            "https://c.tile.opentopomap.org",
        )

        /** Первое зеркала (обратная совместимость с DIAG_TARGETS/тестами). */
        const val TOPO_BASE = "https://a.tile.opentopomap.org"
        private const val TOPO_ZMIN = 12
        private const val TOPO_ZMAX = 13
        private const val MAX_TOPO_TILES = 120
        private const val TOPO_THROTTLE_MS = 1_050L

        @Volatile
        private var appContext: Context? = null

        /** T1.1: вызывается из NavApp.onCreate() — не из Activity. */
        fun init(context: Context) {
            appContext = context.applicationContext
            // BUG-6/FIX-5: инициализация файлового sink'а здесь, а не в lazy
            // внутри Worker — WorkManager создаёт новый экземпляр MapDownloader
            // на каждый запуск, и lazy не успевал сработать до первых dlog().
            runCatching {
                MapsDebugLog.init(java.io.File(context.applicationContext.cacheDir, "download_debug.log"))
            }
        }

        private fun notificationManager(): NotificationManager =
            appContext().getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        /** Жёсткий предохранитель: не качать больше 250 тайлов за задачу. */
        const val MAX_TILES = 250

        /**
         * BUG-3 FIX: Чистая функция для решения о fallback на OpenTopoData.
         *
         * SPEC A/D: fallback вызывается при ЛЮБОМ DemResult.Failed (tripped=true/false).
         * OpenTopoData имеет свой breaker/бюджет и НЕ должен блокироваться чужим breaker'ом.
         *
         * @param r результат провайдера Mapterhorn.
         * @return true если нужно вызвать OpenTopoData.sampleGrid.
         */
        internal fun shouldFallbackToOpenTopoData(r: DemResult): Boolean = r is DemResult.Failed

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
        const val EXTRA_TOPO = "topo"
        const val EXTRA_OSM_RETRY = "osmRetry"

        /**
         * AWS Terrarium elevation-tiles был единственным источником DEM.
         * Оба endpoint'а (path-style и virtual-hosted) недоступны из текущей
         * сети: TLS handshake завершается сбросом соединения. Поэтому не
         * тратим ретраи на заведомо мёртвый источник — MapDownloader
         * сохраняет регион с OSM/топо без DEM, а UI показывает понятную
         * ошибку только для DEM-части.
         */
        val TERRARIUM_MIRRORS = emptyList<String>()

        /** Open-Meteo Elevation API — ветка enabled=false (резерв, см. downloadDem). */
        private const val DEM_API_URL = "https://api.open-meteo.com/v1/elevation"
        private const val DEM_BATCH_SIZE = 100  // Open-Meteo limit: 100 точек на запрос
        private const val DEM_RATE_LIMIT_MS = 10000L  // 10 сек между батчами — Open-Meteo банит при <5 сек
        /** Размер сетки DEM (111×111 = 12321 точек, 124 батча по 100). */
        private const val DEM_GRID = 111

        /**
         * Зум сетки для fallback-ветки OpenTopoData: точечные высоты не
         * зависят от зума, но заголовок v2 требует согласованного значения —
         * берём нативный z13 DEM (максимум, который реально семплируется).
         */
        const val DEM_GRID_ZOOM = DemRaster.NATIVE_DEM_ZOOM

        /**
         * Последний ответ Open-Meteo был 429 (дневной лимит исчерпан).
         * Сетевой сбой 429 не лечит ретрай — единственное действие
         * «прервать цикл и сохранить частичный результат».
         */
        @Volatile
        private var lastElevationWas429 = false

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
         *
         * T1.4: задача additionally помечается ТЕГОМ региона
         * (tag = REGION_TAG_PREFIX + key) и общим TAG, чтобы Activity могла
         * подписаться на прогресс ЛЮБОГО региона через getWorkInfosByTagFlow,
         * а не только дефолтного.
         */
        fun enqueue(context: Context, key: String, lat: Double, lon: Double, sizeKm: Double) {
            enqueueInternal(context, key, lat, lon, sizeKm, topo = false)
        }

        /** То же + растр OpenTopoMap (Фаза 4.1). */
        fun enqueueWithTopo(context: Context, key: String, lat: Double, lon: Double, sizeKm: Double) {
            enqueueInternal(context, key, lat, lon, sizeKm, topo = true)
        }

        /**
         * P3: единственный вежливый повтор OSM для готового региона без osm.json.
         *
         * Повтор идёт через штатный путь enqueue (TAG_PUBLIC + REPLACE), а не
         * через прямой вызов fetchOsm. Поэтому DEM не скачивается заново: в
         * первом же рабочем потоке он находит committed dem_grid.bin и сохраняет
         * его как готовый артефакт, затем выполняет единственную попытку OSM.
         */
        fun enqueueOsmRetry(context: Context, key: String, lat: Double, lon: Double, sizeKm: Double) {
            enqueueInternal(
                context = context,
                key = key,
                lat = lat,
                lon = lon,
                sizeKm = sizeKm,
                topo = false,
                osmRetry = true,
            )
        }

        /**
         * PHYS-фикс (24.12, полевой провал): кандидат на P3-повтор — регион
         * БЕЗ OSM ИЛИ с OSM, но без векторного индекса osm_index.json.
         * Второй случай возник когда P3-ветка качала osm.json, не строя
         * индекс: WebView получал 404 на /osm_index/ и не рисовал улицы/дома
         * («карты в плохом качестве»). hasOsmIndex default=true — старые
         * вызовы/тесты не меняются.
         */
        internal fun shouldRetryMissingOsm(
            ready: Boolean,
            hasDem: Boolean,
            hasOsm: Boolean,
            hasTopo: Boolean,
            hasOsmIndex: Boolean = true,
        ): Boolean = ready && hasDem && !hasTopo && (!hasOsm || !hasOsmIndex)

        const val MIN_OSM_RETRY_BACKOFF_MS = 60_000L
        const val RETRY_NOT_ALLOWED = -1L
        const val RETRY_BACKOFF_WAIT_MS = -2L
        private val osmRetryClaimAttempt = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * Claims the single per-process retry slot. [previousAttemptMs] is the
         * timestamp of a retry already scheduled during this process (0 for none).
         * Returns the allowed enqueue time, or a negative sentinel.
         */
        internal fun tryClaimOsmRetry(
            previousAttemptMs: Long,
            nowMs: Long = System.currentTimeMillis(),
        ): Long {
            if (previousAttemptMs > 0L) return RETRY_NOT_ALLOWED
            if (!osmRetryClaimAttempt.compareAndSet(false, true)) return RETRY_NOT_ALLOWED
            val elapsed = nowMs - previousAttemptMs
            return if (elapsed < MIN_OSM_RETRY_BACKOFF_MS) RETRY_BACKOFF_WAIT_MS else nowMs
        }

        private fun enqueueInternal(
            context: Context,
            key: String,
            lat: Double,
            lon: Double,
            sizeKm: Double,
            topo: Boolean,
            osmRetry: Boolean = false,
        ) {
            // Отменяем ВСЕ предыдущие задачи — одна загрузка за раз
            // (иначе два Worker долбят источник одновременно → 429).
            WorkManager.getInstance(context).cancelAllWorkByTag(TAG_PUBLIC)

            val data = Data.Builder()
                .putString(EXTRA_KEY, key)
                .putDouble(EXTRA_LAT, lat)
                .putDouble(EXTRA_LON, lon)
                .putDouble(EXTRA_SIZE_KM, sizeKm)
                .putInt(EXTRA_ZMIN, TileStore.DEFAULT_DEM_ZOOMS.first)
                .putInt(EXTRA_ZMAX, TileStore.DEFAULT_DEM_ZOOMS.last)
                .putBoolean(EXTRA_TOPO, topo)
                .putBoolean(EXTRA_OSM_RETRY, osmRetry)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                workName(key),
                // REPLACE: повторный enqueue того же ключа ЗАМЕНЯЕТ задачу,
                // а не игнорируется (KEEP молча терял запрос на перекачку).
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<MapDownloader>().apply {
                    setInputData(data)
                    // R1: теги ДОЛЖНЫ включать TAG_PUBLIC — по нему подписан
                    // MainActivity.observeMapsWork() и его читает
                    // activeDownloads(). Приватный [TAG] оставлен только для Log,
                    // тег региона — для отмены/списка докачивающихся.
                    tagsFor(key).forEach { addTag(it) }
                }.build(),
            )
        }

        /**
         * R1: полный набор тегов задачи докачки. [TAG_PUBLIC] обязателен —
         * это публичный контракт наблюдателя прогресса и списка регионов;
         * без него задача для MainActivity невидима («прогресс: 0%» навеки,
         * «регионов нет», молчаливый отказ).
         */
        fun tagsFor(key: String) = listOf(TAG_PUBLIC, regionTag(key))

        fun cancel(context: Context, key: String) {
            WorkManager.getInstance(context).cancelUniqueWork(workName(key))
        }

        /**
         * Отмена ВСЕХ задач скачивания (аварийный флаг).
         * R1: отменять нужно ТОТ ЖЕ тег, по которому наблюдатель видит задачи
         * (TAG_PUBLIC), иначе cancelAll не находит ни одной.
         */
        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelAllWorkByTag(TAG_PUBLIC)
        }

        fun workName(key: String) = "map_download_$key"

        /** T1.4: тег конкретной задачи по региону. */
        fun regionTag(key: String) = REGION_TAG_PREFIX + key

        /**
         * Префикс тега региона: MainActivity вытаскивает ключ докачивающейся
         * задачи из WorkInfo.tags (InputData оттуда не читается).
         */
        const val REGION_TAG_PREFIX = "map_region_"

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