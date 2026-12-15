package com.example.loranav.core

/**
 * Одометрия по GPS-фикам: путь в метрах.
*
 * Ключевая идея (поправка Gemini/Qwen): окна градиента RSSI измеряются НЕ по времени,
 * а по пройденному пути — при 1 пакете / 15–20 с временное окно просто не наполняется.
 */
class Odometer(private val minStepM: Double = 2.5) {

    private var lastLat: Double? = null
    private var lastLon: Double? = null

    /** Суммарный пройденный путь, метры. */
    var totalM: Double = 0.0
        private set

    /** Момент последнего принятого фикса, мс. */
    var lastFixAtMs: Long = 0L
        private set

    /**
     * Добавить фикс; возвращает приращение пути в метрах (0.0, если шаг < minStepM
     * или это первый фикс).
     */
    fun add(lat: Double, lon: Double, tsMs: Long = System.currentTimeMillis()): Double {
        lastFixAtMs = tsMs
        val pLat = lastLat ?: run {
            lastLat = lat; lastLon = lon; return 0.0
        }
        val pLon = lastLon!!
        val step = Geo.distance(pLat, pLon, lat, lon)
        lastLat = lat; lastLon = lon
        if (step < minStepM) return 0.0
        totalM += step
        return step
    }

    fun reset() {
        lastLat = null; lastLon = null; totalM = 0.0; lastFixAtMs = 0L
    }
}