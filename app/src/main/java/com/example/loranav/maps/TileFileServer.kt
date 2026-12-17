package com.example.loranav.maps

import android.webkit.MimeTypeMap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import java.io.File

/**
 * Раздача офлайн-тайлов WebView'у через WebViewAssetLoader-домен app.local:
 *
 *   https://app.local/maps/<key>/osm/{z}/{x}/{y}.pbf  → filesDir/maps/<key>/osm/…
 *   https://app.local/maps/<key>/dem/{z}/{x}/{y}.png  → filesDir/maps/<key>/dem/…
 *
 * Правила (🟡 rev.4):
 *  • только 200 OK — Range-логики НЕТ (loose-store отдаёт файл целиком;
 *    OkHttp/Chromium сам разобьёт запрос при необходимости);
 *  • 🟡 404 на отсутствующий тайл, НЕ null: null уходит в реальную сеть и
 *    виснет офлайн; MapLibre/maplibre-contour 404 переживают корректно;
 *  • MIME: .pbf → application/x-protobuf, .png → image/png.
 *
 * Assets (map.html, glyphs, sprite) раздаёт отдельно
 * [WebViewAssetLoader.AssetsPathHandler] — механизмы не смешиваем:
 * тайлы — этот класс, статика — AssetsPathHandler.
 *
 * Path traversal закрыт: нормализуем канонический путь и проверяем,
 * что он внутри базового каталога.
 */
class TileFileServer(private val store: TileStore) {

    /**
     * WebViewAssetLoader.PathHandler для "/maps/" — подключается в
     * MainActivity: AssetsPathHandler.Builder().addPathHandler("/maps/", handler).
     */
    fun pathHandler(): WebViewAssetLoader.PathHandler = WebViewAssetLoader.PathHandler { path ->
        handle(path)
    }

    /** Прямой вызов из shouldInterceptRequest (альтернатива PathHandler). */
    fun handle(request: WebResourceRequest): WebResourceResponse? =
        handle(request.url.encodedPath ?: return null)

    /**
     * @param path путь вида "/maps/<key>/osm/6/33/21.pbf" (без origin/query).
     * @return 200 с байтами файла, 404 — если тайла нет; null — путь не "/maps/".
     */
    fun handle(path: String): WebResourceResponse? {
        if (!path.startsWith(MAPS_PREFIX)) return null
        val rel = path.removePrefix(MAPS_PREFIX).trimStart('/')
        if (rel.isEmpty() || rel.contains("..")) return notFound(path)
        // резолв: сначала filesDir (скачанные регионы), затем assets (home)
        val f = resolveFromFiles(rel)
        if (f != null) return ok(f, path)
        val a = resolveFromAssets(rel)
        return if (a != null) a else notFound(path)
    }

    private fun resolveFromFiles(rel: String): File? {
        val parts = rel.split('/')
        if (parts.size < 3) return null
        val key = parts[0]
        val base = store.resolveTilesDir(key) ?: return null
        val f = File(base, parts.subList(1, parts.size).joinToString("/"))
        // защита от path traversal внутри каталога региона
        val canonBase = base.canonicalFile
        val canonF = f.canonicalFile
        if (!canonF.path.startsWith(canonBase.path + File.separator)) return null
        return f.takeIf { it.isFile }
    }

    private fun resolveFromAssets(rel: String): WebResourceResponse? {
        val parts = rel.split('/')
        if (parts.size < 3) return null
        val key = parts[0]
        val assetPath = "maps/$key/" + parts.subList(1, parts.size).joinToString("/")
        return runCatching {
            val bytes = store.assetsOpen(assetPath) ?: return null
            okBytes(bytes, assetPath)
        }.getOrNull()
    }

    private fun ok(f: File, path: String): WebResourceResponse =
        okBytes(f.readBytes(), path)

    private fun okBytes(bytes: ByteArray, path: String): WebResourceResponse {
        val r = WebResourceResponse(mimeFor(path), null, bytes.inputStream())
        r.setStatusCodeAndReasonPhrase(200, "OK")
        return r
    }

    private fun notFound(path: String): WebResourceResponse {
        val r = WebResourceResponse("text/plain", null, ByteArray(0).inputStream())
        r.setStatusCodeAndReasonPhrase(404, "Not Found")
        return r
    }

    companion object {
        const val MAPS_PREFIX = "/maps/"

        /**
         * MIME-таблица: .pbf критичен — application/x-protobuf.
         * MimeTypeMap не знает .pbf, переопределяем явно.
         */
        fun mimeFor(path: String): String {
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext == "pbf" || ext == "protobuf") return "application/x-protobuf"
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            return when (ext) {
                "png" -> "image/png"
                "json" -> "application/json"
                else -> "application/octet-stream"
            }
        }
    }
}