package com.example.loranav.core

/**
 * B5/Т3: детектор залипшей fusion-матрицы.
 *
 * Полевые логи 22.12 (участки 11:39–11:45 и 12:17–12:22): при acc=3
 * TYPE_ROTATION_VECTOR отдавал ПОБИТОВО идентичные event.values минутами,
 * хотя телефон лежал в руке. Watchdog «КУРС ЗАЛИП» в движке это не ловил —
 * он мерял изменение РЕЗУЛЬТАТА (азимута), а залипал ВХОД.
 *
 * Логика: rotation-вектор считается заморозившимся, если он не меняется
 * дольше [staleMs], а акселерометр за тот же период менялся — телефон в
 * руках, но fusion отдаёт кэш. Если и акселерометр неподвижен (телефон
 * лежит на месте) — это НЕ залипание.
 *
 * Часы — МОНОТОННЫЕ (elapsedRealtime, event.timestamp/1_000_000), по
 * таблице часов проекта. Чистая математика — тестируется без Android.
 */
class RotationFreezeDetector(
    /** Порог «вектор не меняется» — залипание, мс. */
    private val staleMs: Long = DEFAULT_STALE_MS,
    /** Относительный порог изменения вектора (сумма |Δ| по компонентам). */
    private val tolerance: Double = DEFAULT_TOLERANCE,
) {
    private var lastRot: FloatArray? = null
    private var lastRotChangeMs: Long = 0L
    private var lastAcc: FloatArray? = null
    private var lastAccChangeMs: Long = 0L

    /**
     * Кормить кадр rotation-вектора (event.values, 5 элементов).
     * @return текущий признак залипания после обновления
     */
    fun updateRotation(values: FloatArray, nowMs: Long): Boolean {
        val prev = lastRot
        if (prev == null || delta(prev, values) > tolerance) {
            lastRotChangeMs = nowMs
        }
        lastRot = values.copyOf()
        return frozen(nowMs)
    }

    /** Кормить кадр акселерометра (event.values, 3 элемента). */
    fun updateAccel(values: FloatArray, nowMs: Long) {
        val prev = lastAcc
        if (prev == null || delta(prev, values) > tolerance) {
            lastAccChangeMs = nowMs
        }
        lastAcc = values.copyOf()
    }

    /**
     * Залипание: rotation-вектор неподвижен дольше [staleMs], но акселерометр
     * за это же окно шевелился. Если акселерометр тоже неподвижен — телефон
     * лежит, fusion честно не меняется, залипания нет.
     */
    fun frozen(nowMs: Long): Boolean {
        val rotAge = nowMs - lastRotChangeMs
        if (rotAge <= staleMs) return false
        // Акселерометр менялся ПОСЛЕ последнего оживления rotation-вектора —
        // значит телефон двигался всю «заморозку».
        return lastAccChangeMs > nowMs - staleMs ||
            (lastAccChangeMs > lastRotChangeMs && lastAccChangeMs > nowMs - staleMs * 3)
    }

    /** Сброс состояния (после recovery/перерегистрации листенера). */
    fun reset() {
        lastRot = null
        lastAcc = null
        lastRotChangeMs = 0L
        lastAccChangeMs = 0L
    }

    private fun delta(a: FloatArray, b: FloatArray): Double {
        val n = minOf(a.size, b.size)
        var acc = 0.0
        for (i in 0 until n) acc += kotlin.math.abs(a[i].toDouble() - b[i].toDouble())
        return acc
    }

    companion object {
        /** Порог залипания по умолчанию — как HEADING_STALE_MS движка, мс. */
        const val DEFAULT_STALE_MS = 8_000L

        /** Суммарное |Δ| по компонентам, ниже которого кадр = «тот же». */
        const val DEFAULT_TOLERANCE = 1e-4
    }
}