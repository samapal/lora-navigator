package com.example.loranav.core

/**
 * B5/Т2: достоверность магнитометра ПО ДАННЫМ, а не по SENSOR_STATUS.
 *
 * Полевые логи 22.12 (Xiaomi/LineageOS): onAccuracyChanged застрял в 3
 * (SENSOR_STATUS_HIGH) на всю сессию, поэтому compassUntrusted (порог <2)
 * никогда не срабатывал, хотя магнитная обстановка деградировала.
 * Проверяем сырые данные: норма магнитного поля |B| должна быть близка к
 * модели WMM (ожидаемое поле = GeomagneticField.fieldStrength), а её
 * разброс в окне — мал.
 *
 * ## Единицы: µT (микротесла) vs nT (нанотеслы)
 *
 * Все значения нормы поля в этом классе — в **микротеслах (µT)**, как и
 * `TYPE_MAGNETIC_FIELD` (SensorEvent.values в µT). `GeomagneticField.getFieldStrength()`
 * возвращает **нанотеслы (nT, ~49500 nT для Москвы)**, поэтому вызывающий код
 * обязан конвертировать: `fieldStrength / 1000.0` → µT (~49.5 µT).
 * Без этой конверсии сравнение 52.8 µT против 49500 nT давало вечный
 * `magBad=true` (дефект из полевого лога 25.12, Новосибирск).
 * Конвенция: 1 Тесла = 10⁶ µT = 10⁹ nT.
 * Пороги [MIN_EXPECTED_FIELD_RATIO] / [MAX_EXPECTED_FIELD_RATIO]
 * применяются к ожидаемой норме в тех же µT, что и замер.
 *
 * Критерии unreliable:
 *  - норма вне [0.6·F, 1.4·F] — рядом железо/магнит или магнитометр
 *    размагничен; широкий допуск покрывает static bias платы T114,
 *    но всё ещё ловит saturation/failure;
 *  - std окна > `maxStdUtl` мкТл (по умолчанию [DEFAULT_MAX_STD_UTL]) —
 *    поля «шумит» (вибрации серво, дребезг датчика).
 *
 * Чистая математика с явным состоянием экземпляра — тестируется без Android.
 */
class MagneticHealth(
    /** Окно замеров нормы для std-проверки. */
    private val windowSize: Int = DEFAULT_WINDOW,
    /** Максимальный std нормы в окне, мкТл. */
    private val maxStdUtl: Double = DEFAULT_MAX_STD_UTL,
) {
    private val window = ArrayDeque<Double>()
    private var unreliable = false

    /** Текущий вердикт (читается сервисом для лога и проброса в движок). */
    val isUnreliable: Boolean get() = unreliable

    /**
     * Скармить новый замер нормы |B| (мкТл) с ожидаемой по модели величиной.
     * Ожидание может приходить с задержкой (кэш GeomagneticField) — до
     * первого ненулевого ожидания вердикт «достоверно» (мягкая деградация).
     *
     * @return текущий признак недостоверности после обновления
     */
    fun update(normUtl: Double, expectedFieldUtl: Double): Boolean {
        if (expectedFieldUtl <= 0.0) return unreliable
        window.addLast(normUtl)
        while (window.size > windowSize) window.removeFirst()
        val lo = expectedFieldUtl * MIN_EXPECTED_FIELD_RATIO
        val hi = expectedFieldUtl * MAX_EXPECTED_FIELD_RATIO
        val outOfBand = normUtl !in lo..hi
        val tooNoisy = window.size >= windowSize && std() > maxStdUtl
        unreliable = outOfBand || tooNoisy
        return unreliable
    }

    private fun std(): Double {
        val n = window.size
        if (n < 2) return 0.0
        val mean = window.sum() / n
        var acc = 0.0
        for (v in window) acc += (v - mean) * (v - mean)
        return kotlin.math.sqrt(acc / n)
    }

    /** Сброс состояния (новая сессия / после восстановления). */
    fun reset() {
        window.clear()
        unreliable = false
    }

    companion object {
        /** Окон для std-проверки: 10 замеров ≈ 1 с при 10 Гц. */
        const val DEFAULT_WINDOW = 10

        /** Максимальный std нормы поля, мкТл. */
        const val DEFAULT_MAX_STD_UTL = 5.0

        /** T114: нижняя граница нормы поля относительно expected geomagnetic norm. */
        const val MIN_EXPECTED_FIELD_RATIO = 0.60

        /** T114: верхняя граница нормы поля относительно expected geomagnetic norm. */
        const val MAX_EXPECTED_FIELD_RATIO = 1.40
    }
}