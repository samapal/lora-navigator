package com.example.loranav.core

/**
 * Одометрия по GPS-фикам: путь в метрах.
 *
 * Ключевая идея (поправка Gemini/Qwen): окна градиента RSSI измеряются НЕ по времени,
 * а по пройденному пути — при 1 пакете / 15–20 с временное окно просто не наполняется.
 *
 * T1.2: шаг считается от ПОСЛЕДНЕЙ ПРИНЯТОЙ точки ([lastAcceptedFix]), а не от
 * последнего увиденного фикса, и порог шага учитвает точность GNSS:
 * `max(minStepM, accuracyM · 0.85)`. Иначе шум стояния (8–15 м в лесу)
 * накапливался бы в «путь» и сдвигал градиент; обратный случай — медленная
 * реальная ходьба при speed = 0 (часто в лесу GNSS скорость не выдаёт) —
 * спасается движением-гейтом: `speedMps ≥ 0.4 && step ≥ minStepM`.
 */
class Odometer(private val minStepM: Double = 2.5) {

    private var lastAcceptedFix: OwnFix? = null

    /** Суммарный пройденный путь, метры. */
    var totalM: Double = 0.0
        private set

    /** Момент последнего принятого фикса, мс. */
    var lastFixAtMs: Long = 0L
        private set

    /**
     * Добавить фикс; возвращает приращение пути в метрах (0.0, если шаг не
     * принят или это первый фикс).
     *
     * accept = `step ≥ max(minStepM, accuracyM · 0.85)`
     *          ИЛИ (`speedMps ≥ MIN_SPEED_MPS` И `step ≥ minStepM`).
     * Путь приращивается ТОЛЬКО принятым шагом, база следующего шага —
     * последняя ПРИНЯТАЯ точка (отвергнувший шумный фикс её не сдвигает).
     */
    fun add(lat: Double, lon: Double, accuracyM: Float, speedMps: Float, tsMs: Long): Double {
        lastFixAtMs = tsMs
        val prev = lastAcceptedFix
        if (prev == null) {
            lastAcceptedFix = OwnFix(lat, lon, accuracyM, speedMps, tsMs)
            return 0.0
        }
        val step = Geo.distance(prev.lat, prev.lon, lat, lon)
        val noiseFloor = maxOf(minStepM, accuracyM.toDouble() * ACCURACY_FACTOR)
        val accepted = step >= noiseFloor ||
            (speedMps >= MIN_SPEED_MPS && step >= minStepM)
        if (!accepted) return 0.0
        totalM += step
        lastAcceptedFix = OwnFix(lat, lon, accuracyM, speedMps, tsMs)
        return step
    }

    /**
     * Старый 3-аргументный вызов (без точности/скорости): точность неизвестна —
     * считаем фикс шумным порогом [minStepM], скорость неизвестна — движок
     * «стояния» не принимается. Оставлен для совместимости вызовов/тестов.
     */
    fun add(lat: Double, lon: Double, tsMs: Long): Double =
        add(lat, lon, accuracyM = 0f, speedMps = 0f, tsMs = tsMs)

    fun reset() {
        lastAcceptedFix = null
        totalM = 0.0
        lastFixAtMs = 0L
    }

    companion object {
        /** Tочность GNSS умножается на этот коэффициент — порог шума стояния. */
        const val ACCURACY_FACTOR = 0.85

        /** Скорость (м/с), при которой шаг ≥ minStepM принимается даже под шумом. */
        const val MIN_SPEED_MPS = 0.4f
    }
}