package com.example.loranav.core

/**
 * D1 (трек): чистая JVM-модель накопления трека в МИРОВОМ формате.
 *
 * Зеркалит рантайм-логику `trailPush()` в lora-navigator.html (WebView), чтобы
 * геометрию можно было покрыть юнит-тестами без WebView. Раньше трек хранился
 * в ЛОКАЛЬНЫХ метрах от центра участка A; при перестройке участка (смена A)
 * старые точки «телепортировались» на вектор смены центра и уезжали за ±R, а
 * кламп в проекции рисовал фантомный луч к углу кадра. Теперь точки — абсолютные
 * {lat,lon} и НЕ зависят от центра участка.
 *
 * Семантика записи (parity с trailPush):
 *  - первая точка пишется без телепорт-гейта (сравнивать не с чем);
 *  - шаг ≤ [minStepM] → дедуп (точка НЕ добавляется, слияние с последней);
 *  - шаг ≥ [gapM] → точка пишется с маркером разрыва сегмента (breakSegment):
 *    рисующий делает moveTo, а не lineTo (иначе фантомная прямая между
 *    distant-точками); точку НЕ выбрасываем — иначе после реального прыжка
 *    трек потерял бы истинную позицию;
 *  - обрезка по количеству ([maxPoints]) и по возрасту ([maxAgeMs]).
 */
class TrailLog(
    private val minStepM: Double = 8.0,
    private val gapM: Double = 300.0,
    private val maxPoints: Int = 250,
    private val maxAgeMs: Long = 30 * 60 * 1000L,
) {
    data class Point(val lat: Double, val lon: Double, val tsMs: Long, val breakSegment: Boolean = false)

    private val points = ArrayDeque<Point>()

    val size: Int get() = points.size
    fun snapshot(): List<Point> = points.toList()
    fun last(): Point? = points.lastOrNull()
    fun clear() = points.clear()

    /**
     * Добавить мировую точку. [nowMs] — время фикса (мс). Возвращает true, если
     * точка добавлена (не дедуп).
     */
    fun add(lat: Double, lon: Double, nowMs: Long): Boolean {
        val prev = points.lastOrNull()
        if (prev == null) {
            // Первая точка после холодного старта — без телепорт-гейта.
            points.addLast(Point(lat, lon, nowMs))
            trim(nowMs)
            return true
        }
        val d = Geo.distance(prev.lat, prev.lon, lat, lon)
        if (d <= minStepM) return false // дедуп: слияние с последней точкой
        val brk = d >= gapM // телепорт-гейт: разрыв сегмента
        points.addLast(Point(lat, lon, nowMs, brk))
        trim(nowMs)
        return true
    }

    private fun trim(nowMs: Long) {
        while (points.size > maxPoints) points.removeFirst()
        while (points.size > 1 && nowMs - points.first().tsMs > maxAgeMs) points.removeFirst()
    }
}