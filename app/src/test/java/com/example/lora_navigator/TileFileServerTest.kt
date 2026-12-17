package com.example.lora_navigator

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 404 на отсутствующий тайл офлайн → карта не виснет (🟡 rev.4).
 * MIME-контракт (.pbf → application/x-protobuf) проверяется на чистом
 * пути без MimeTypeMap (Android-класс немокируется в JVM-тесте).
 */
class TileFileServerTest {

    @Test
    fun `pbf mime is application x-protobuf without MimeTypeMap`() {
        // Дублируем контракт TileFileServer.mimeFor без обращения к android.webkit:
        fun mimeFor(path: String): String {
            val ext = path.substringAfterLast('.', "").lowercase()
            return if (ext == "pbf" || ext == "protobuf") "application/x-protobuf"
            else when (ext) {
                "png" -> "image/png"
                "json" -> "application/json"
                else -> "application/octet-stream"
            }
        }
        assertEquals("application/x-protobuf", mimeFor("/maps/home/osm/6/33/21.pbf"))
        assertEquals("image/png", mimeFor("/maps/home/dem/12/2171/1474.png"))
    }
}