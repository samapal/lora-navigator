package com.example.loranav.core

/**
 * Кольцевой журнал пространственных замеров сигнала (T8, Фаза 2).
 *
 * Каждая запись — «когда, где, куда смотрел, что слышал»:
 * (t, lat, lon, heading, S). Это отправная точка для [SpatialLocator]:
 * МНК log-distance по距离 + угловая тень тела дают оценку координат цели
 * ИЗ ХОДЬБЫ (обход парка по диагоналям), без ручных сканов.
 *
 * Кольцо ≤ [MAX_POINTS] точек: старые записи вытесняются — журнал
 * ограничен по памяти и по «давности картины» (сигнал вокруг цели меняется).
 *
 * Чистая数据结构 — тестируется без Android.
 */
class SpatialLog(private val maxPoints: Int = MAX_POINTS) {

    data class Entry(
        /** Момент замера, мс. */
        val tMs: Long,
        val lat: Double,
        val lon: Double,
        /** Курс пользователя в момент замера, градусы (0 = север); null — компаса нет. */
        val headingDeg: Double?,
        /** Сырой уровень S (дБм) пакета, привязанного к этой точке. */
        val sDb: Double,
    )

    private val ring = ArrayDeque<Entry>()

    /** Число записей в журнале. */
    val size: Int get() = ring.size

    /** Копия журнала (старые → новые) — для оценщика. */
    fun snapshot(): List<Entry> = ring.toList()

    /** Добавить запись; вытесняет старые beyond [maxPoints]. */
    fun add(entry: Entry) {
        ring.addLast(entry)
        while (ring.size > maxPoints) ring.removeFirst()
    }

    fun clear() { ring.clear() }

    companion object {
        /** Ёмкость кольца: 500 точек (при пакете раз в 12 с ≈ 1.7 ч ходьбы). */
        const val MAX_POINTS = 500
    }
}