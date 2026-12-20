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
 *
 * Правила:
 *  * ServerSocket синхронно на InetAddress.getByName("127.0.0.1") с портом 0
 *    (динамический свободный порт); localPort доступен сразу после start();
 *  * тайл найден - 200 OK + image/png + immutable-кэш + CORS *;
 *  * тайл отсутствует - мгновенный 404 с Content-Length: 0 (НИКАКОГО
 *    онлайн-fallback: WebView на file:// не должен висеть в сети);
 *  * таймаут чтения сокета 2000 мс; stop() закрывает сокет и пул потоков.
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
        if (!path.startsWith(DEM_PREFIX)) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val rel = path.removePrefix(DEM_PREFIX).trimStart('/')
        if (rel.isEmpty() || rel.contains("..")) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val parts = rel.split("/")
        if (parts.size != 4 || parts[3].lowercase() != "png") {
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
        val canonBase = base.canonicalFile
        val canonF = runCatching { f.canonicalFile }.getOrNull()
        if (canonF == null || !canonF.isFile ||
            !canonF.path.startsWith(canonBase.path + File.separator)
        ) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        val bytes = runCatching { f.readBytes() }.getOrNull()
        if (bytes == null) {
            respond(out, 404, "Not Found", ByteArray(0))
            return
        }
        respond(out, 200, "OK", bytes, contentType = "image/png")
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
        const val DEM_PREFIX = "/dem/"
        private const val SOCKET_TIMEOUT_MS = 2000
        private const val MAX_THREADS = 4

        /**
         * Контракт MIME для /dem/...png (проверяется юнит-тестом без Socket):
         * 200 -> image/png; всё остальное -> null (404 с пустым телом).
         */
        fun tileContentType(path: String): String? =
            if (path.startsWith(DEM_PREFIX) && path.lowercase().endsWith(".png")) "image/png" else null
    }
}