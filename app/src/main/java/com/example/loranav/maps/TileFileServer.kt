package com.example.loranav.maps

import android.util.Log
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Локальный HTTP-сервер раздачи офлайн-тайлов для WebView (Block 05):
 *
 *   GET /dem/<key>/<z>/<x>/<y>.png -> filesDir/maps/<key>/dem/<z>/<x>/<y>.png
 *   GET /osm/<key>.json            -> filesDir/maps/<key>/osm.json        (application/json)
 *   GET /topo/<key>/<z>/<x>/<y>.png-> filesDir/maps/<key>/topo/<z>/<x>/<y>.png
 *
 * Правила:
 *  * ServerSocket синхронно на InetAddress.getByName("127.0.0.1") с портом 0
 *    (динамический свободный порт); localPort доступен сразу после start();
 *  * тайл найден - 200 OK + image/png + immutable-кэш + CORS *;
 *  * тайл отсутствует - мгновенный 404 с Content-Length: 0 (НИКАКОГО
 *    онлайн-fallback: WebView на file:// не должен висеть в сети);
 *  * таймаут чтения сокета 15000 мс (15 с) для тяжёлых файлов (osm.json ~10 МБ);
 *    stop() закрывает сокет и пул потоков.
 *
 * Это обход file://-CORS БЕЗ WebViewAssetLoader / androidx.webkit /
 * виртуальных доменов: страница грузится как file:///android_asset/... как раньше.
 */
class TileFileServer(private val store: TileStore) {

    @Volatile
    var localPort: Int = 0
        private set

    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private val running = AtomicBoolean(false)
    private val serverThread = AtomicReference<Thread?>()

    /**
     * Запуск синхронный: после возврата localPort > 0 или исключение.
     * Повторный start() при работающем сервере - no-op.
     */
    @Synchronized
    fun start() {
        if (running.get()) return
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        serverSocket = ss
        localPort = ss.localPort
        running.set(true)
        val pool = Executors.newFixedThreadPool(MAX_THREADS)
        executor = pool
        val t = Thread(
            {
                while (running.get() && !ss.isClosed) {
                    val sock = try {
                        ss.accept()
                    } catch (e: Exception) {
                        break
                    }
                    pool.execute { handleConnection(sock) }
                }
            },
            "TileFileServer",
        )
        t.isDaemon = true
        serverThread.set(t)
        t.start()
        Log.i(TAG, "started on 127.0.0.1:$localPort")
    }

    /** Безопасная остановка: закрыть сокет и пул потоков. */
    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        runCatching { executor?.shutdownNow() }
        runCatching { serverThread.get()?.join(500) }
        serverSocket = null
        executor = null
        localPort = 0
        Log.i(TAG, "stopped")
    }

    private fun handleConnection(sock: Socket) {
        try {
            sock.soTimeout = SOCKET_TIMEOUT_MS
            val input = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val requestLine = input.readLine() ?: return
            // Вычерпываем заголовки до пустой строки
            while (true) {
                val h = input.readLine() ?: break
                if (h.isEmpty()) break
            }
            val parts = requestLine.split(" ")
            val stream: OutputStream = sock.getOutputStream()
            if (parts.size < 2 || parts[0] != "GET") {
                respond(stream, 404, "Not Found", ByteArray(0))
            } else {
                val path = parts[1].substringBefore('?')
                serveTile(path, stream)
            }
        } catch (e: Exception) {
            // Таймаут/обрыв соединения - просто закрываем
        } finally {
            runCatching { sock.close() }
        }
    }

    /**
     * /dem/<key>/<z>/<x>/<y>.png - только из активного региона TileStore;
     * защита от path traversal каноническими путями.
     */
    private fun serveTile(path: String, out: OutputStream) {
        if (DEBUG_LOG) Log.i(TAG, "req: $path")
        if (!path.startsWith(DEM_PREFIX)) {
            // Фаза 2: /osm/<key>.json — векторные OSM-данные региона
            if (path.startsWith(OSM_PREFIX)) {
                serveOsm(path, out)
                return
            }
            // Фаза 7: /osm_index/<key>.json — пространственный индекс оверлея.
            // ВАЖНО: проверка ДО OSM_PREFIX невозможна (префиксы не пересекаются),
            // но порядок фиксирован: /osm_index/ начинается с "/osm" — отдельная
            // ветка обязательна, иначе ключ «index/...» ушёл бы в serveOsm.
            if (path.startsWith(OSM_INDEX_PREFIX)) {
                serveOsmIndex(path, out)
                return
            }
            // Фаза 4: /topo/<key>/<z>/<x>/<y>.png — растр OpenTopoMap
            if (path.startsWith(TOPO_PREFIX)) {
                serveTopo(path, out)
                return
            }
            // Open-Meteo DEM: /dem_grid/<key>.bin — бинарная DEM-сетка
            if (path.startsWith(DEM_GRID_PREFIX) && path.endsWith(".bin")) {
                serveDemGrid(path, out)
                return
            }
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val rel = path.removePrefix(DEM_PREFIX).trimStart('/')
        if (rel.isEmpty() || rel.contains("..")) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val parts = rel.split("/")
        /* БАГФИКС: раньше проверялось parts[3] == "png" (весь элемент), а не
           расширение ".png" — последний сегмент это «<y>.png», поэтому условие
           никогда не проходило и КАЖДЫЙ DEM-тайл отдавал 404 → карта пустая. */
        if (parts.size != 4 || !parts[3].lowercase().endsWith(".png")) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val key = parts[0]
        val base = store.resolveTilesDir(key)
        if (base == null) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val f = File(base, "dem/${parts[1]}/${parts[2]}/${parts[3]}")
        respondFile(f, base, out, "image/png")
    }

    /**
     * /osm/<key>.json — application/json, CORS *, те же правила
     * path-traversal, что и для DEM. 404 без fallback: WebView на file://
     * не должен висеть в сети.
     */
    private fun serveOsm(path: String, out: OutputStream) {
        val key = osmKeyFromPath(path)
        if (key == null) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val base = store.resolveTilesDir(key)
        if (base == null) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        respondFile(File(base, "osm.json"), base, out, "application/json")
    }

    /**
     * Фаза 7: /osm_index/<key>.json — пространственный индекс векторного
     * оверлея (OsmIndexBuilder). application/json, те же правила
     * path-traversal. 404 без fallback: старый регион без индекса →
     * WebView честно уходит на растровый путь.
     */
    private fun serveOsmIndex(path: String, out: OutputStream) {
        val rel = path.removePrefix(OSM_INDEX_PREFIX).trimStart('/')
        if (rel.isEmpty() || rel.contains("..") || !rel.lowercase().endsWith(".json")) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val key = rel.dropLast(5)
        if (key.isEmpty() || key.contains('/')) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val base = store.resolveTilesDir(key)
        if (base == null) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        respondFile(File(base, "osm_index.json"), base, out, "application/json")
    }

    /**
     * /topo/<key>/<z>/<x>/<y>.png — растр OpenTopoMap (Фаза 4).
     * Те же правила: только из активного региона, канонический путь.
     */
    private fun serveTopo(path: String, out: OutputStream) {
        val rel = path.removePrefix(TOPO_PREFIX).trimStart('/')
        if (rel.isEmpty() || rel.contains("..")) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val parts = rel.split("/")
        /* БАГФИКС (тот же, что в serveTile): проверка расширения ".png", а не
           равенства элемента «png» — иначе топотайлы всегда 404. */
        if (parts.size != 4 || !parts[3].lowercase().endsWith(".png")) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val base = store.resolveTilesDir(parts[0])
        if (base == null) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        respondFile(File(base, "topo/${parts[1]}/${parts[2]}/${parts[3]}"), base, out, "image/png")
    }

    /**
     * /dem_grid/<key>.bin — бинарная DEM-сетка Open-Meteo (application/octet-stream).
     * Те же правила path-traversal, что и для DEM/OSM/topo.
     */
    private fun serveDemGrid(path: String, out: OutputStream) {
        val rel = path.removePrefix(DEM_GRID_PREFIX).trimStart('/')
        if (rel.isEmpty() || rel.contains("..") || !rel.endsWith(".bin")) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val key = rel.removeSuffix(".bin")
        if (key.isEmpty() || key.contains('/')) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val base = store.resolveTilesDir(key)
        if (base == null) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        respondFile(File(base, "dem_grid.bin"), base, out, "application/octet-stream")
    }

    /**
     * Общая раздача файла: канонический путь внутри каталога региона
     * (защита от ../), 200 + MIME или мгновенный 404 без fallback.
     */
    private fun respondFile(f: File, base: File, out: OutputStream, contentType: String) {
        val canonBase = base.canonicalFile
        val canonF = runCatching { f.canonicalFile }.getOrNull()
        val ok = canonF != null && canonF.isFile &&
            canonF.path.startsWith(canonBase.path + File.separator)
        if (!ok) {
            // Диагностика полевых 404 «файл есть, а сервер отдаёт 404»: без этого
            // лога нельзя отличить «тайла нет» от «путь не тот»/«нет доступа».
            Log.w(
                TAG,
                "404: ${f.path} exists=${f.isFile} canRead=${f.canRead()} " +
                    "len=${if (f.isFile) f.length() else -1} " +
                    "base=${canonBase.path} canon=${canonF?.path} (null=${canonF == null})",
            )
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        // Потоковая раздача: не выделяем 10 МБ в куче для каждого запроса.
        // File.length() даёт Content-Length; copyTo() потоково читает файл.
        val fileLen = f.length()
        val header = buildResponseHeader(200, "OK", fileLen, contentType)
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        runCatching { f.inputStream().use { it.copyTo(out) } }.getOrElse {
            Log.w(TAG, "copy failed: ${f.path}")
        }
        out.flush()
    }

    /** Собирает HTTP-заголовки ответа. */
    private fun buildResponseHeader(
        code: Int,
        reason: String,
        contentLength: Long,
        contentType: String? = null,
    ): String {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(contentLength).append("\r\n")
        if (code == 200) {
            sb.append("Cache-Control: max-age=31536000, immutable\r\n")
        }
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Connection: close\r\n\r\n")
        return sb.toString()
    }

    private fun respond(
        out: OutputStream,
        code: Int,
        reason: String,
        body: ByteArray,
        contentType: String? = null,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        if (code == 200) {
            sb.append("Cache-Control: max-age=31536000, immutable\r\n")
        }
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    companion object {
        private const val TAG = "TileFileServer"

        /**
         * Извлечение ключа OSM из пути /osm/<key>.json.
         *
         * BUG-2 FIX: раньше использовался substringBeforeLast('.'), что обрезало
         * точечный ключ «47.488_40.081_9» до «47». Теперь ключ = rel целиком
         * без суффикса ".json" (dropLast(5)), согласованно с guard
         * rel.lowercase().endsWith(".json").
         *
         * Валидация:
         *  - префикс /osm/
         *  - суффикс .json (case-insensitive)
         *  - запрет ".." (path traversal)
         *  - запрет '/' внутри ключа
         *  - пустой ключ → null
         *
         * @return ключ региона или null если путь невалиден.
         */
        fun osmKeyFromPath(path: String): String? {
            if (!path.startsWith(OSM_PREFIX)) return null
            val rel = path.removePrefix(OSM_PREFIX).trimStart('/')
            if (rel.isEmpty() || rel.contains("..") || !rel.lowercase().endsWith(".json")) {
                return null
            }
            // Ключ = rel ЦЕЛИКОМ без суффикса ".json" (5 символов).
            val key = rel.dropLast(5)
            if (key.isEmpty() || key.contains('/')) {
                return null
            }
            return key
        }

        /**
         * Диагностика полевых 404 (тест офлайн-карт): логируем каждый запрос
         * и причину отказа. На проде можно выключить.
         */
        private const val DEBUG_LOG = true
        const val DEM_PREFIX = "/dem/"

        /** Фаза 2: GET /osm/<key>.json → filesDir/maps/<key>/osm.json. */
        const val OSM_PREFIX = "/osm/"

        /** Фаза 7: GET /osm_index/<key>.json → filesDir/maps/<key>/osm_index.json. */
        const val OSM_INDEX_PREFIX = "/osm_index/"

        /** Фаза 4: GET /topo/<key>/<z>/<x>/<y>.png → растр OpenTopoMap. */
        const val TOPO_PREFIX = "/topo/"

        /** Open-Meteo DEM: GET /dem_grid/<key>.bin → бинарная DEM-сетка. */
        const val DEM_GRID_PREFIX = "/dem_grid/"

        private const val SOCKET_TIMEOUT_MS = 15_000
        private const val MAX_THREADS = 4

        /**
         * Контракт MIME для /dem/...png (проверяется юнит-тестом без Socket):
         * 200 -> image/png; всё остальное -> null (404 с пустым телом).
         */
        fun tileContentType(path: String): String? =
            if (path.startsWith(DEM_PREFIX) && path.lowercase().endsWith(".png")) "image/png" else null

        /**
         * Контракт MIME для всех маршрутов (/dem/, /osm/, /topo/, /dem_grid/).
         * null — 404 с пустым телом (НИКАКОГО онлайн-fallback).
         */
        fun contentType(path: String): String? = when {
            tileContentType(path) != null -> "image/png"
            // Фаза 7: /osm_index/ ПРОВЕРЯЕТСЯ ДО /osm/ — префиксы "/osm/" и
            // "/osm_index/" не пересекаются, но порядок защищает от опечаток.
            path.startsWith(OSM_INDEX_PREFIX) &&
                path.lowercase().endsWith(".json") &&
                !path.contains("..") -> "application/json"
            path.startsWith(OSM_PREFIX) &&
                path.lowercase().endsWith(".json") &&
                !path.contains("..") -> "application/json"
            path.startsWith(TOPO_PREFIX) && path.lowercase().endsWith(".png") -> "image/png"
            path.startsWith(DEM_GRID_PREFIX) && path.endsWith(".bin") &&
                !path.contains("..") -> "application/octet-stream"
            else -> null
        }
    }
}