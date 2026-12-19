package com.example.loranav.core

import kotlin.math.abs
import kotlin.math.atan2

/**
 * Азимут телефона для пеленга «телом-экраном» (хват вертикально у груди).
 *
 * `SensorManager.getOrientation()` без remap даёт азимут оси +Y корпуса и корректен
 * только когда телефон лежит горизонтально. При вертикальном хвате «экраном к себе»
 * ось, которая смотрит на цель («куда смотрит человек»), — это −Z корпуса (сквозь
 * заднюю крышку). Для горизонтального хвата (телефон в вытянутой руке, антенна
 * вертикально) остаётся ось +Y.
 *
 * Матрица поворота R (_device → world_, ENU): столбцы — оси корпуса в мировых
 * координатах. В системе Android: +X восток, +Y север, +Z вверх.
 *  - ось +Y корпуса в мире: (R[1], R[4]) = (восток, север);
 *  - ось −Z корпуса в мире: (−R[2], −R[5]).
 * Азимут = atan2(восток, север), затем магнитное → истинный север по склонению
 * (GeomagneticField.declination, ~+10…12° для средней полосы России).
 *
 * Чистая математика — тестируется без Android.
 */
object AzimuthEstimator {

    /** Телефон считаем «почти горизонтальным», если |R[8]| (cos наклона) > порога. */
    private const val FLAT_THRESHOLD = 0.7f

    /**
     * Истинный азимут (0 = север, 90 = восток), градусы — для ДИАГНОСТИКИ
     * (лог «raw» в MainActivity). ОСЬ выбирается жёстко по |R[8]| > 0.7 —
     * именно этот жёсткий выбор и давал скачок ~90° при наклоне ≈45°;
     * для навигации используется [trueAzimuthHeld] с гистерезисом.
     *
     * @param rotationMatrix 9 элементов из SensorManager.getRotationMatrixFromVector
     * @param absR8          |R[8]| — используется для выбора «плоский/вертикальный» хват
     * @param declinationDeg магнитное склонение в точке (+, восточное), градусы
     */
    fun trueAzimuth(rotationMatrix: FloatArray, absR8: Float, declinationDeg: Double): Double {
        val east: Double
        val north: Double
        if (absR8 > FLAT_THRESHOLD) {
            // Горизонтальный хват: направление на цель задаёт ось +Y корпуса
            east = rotationMatrix[1].toDouble()
            north = rotationMatrix[4].toDouble()
        } else {
            // Вертикальный хват «экраном к себе»: ось −Z корпуса («сквозь крышку»)
            east = -rotationMatrix[2].toDouble()
            north = -rotationMatrix[5].toDouble()
        }
        val az = Math.toDegrees(atan2(east, north)) + declinationDeg
        return (az % 360.0 + 360.0) % 360.0
    }

    // ── Выбор оси с гистерезисом ──────────────────────────────────────────────

    /**
     * Границы переходной зоны |R[8]|, где |R[8]| = cos(наклон).
     *
     * ВНИМАНИЕ на направление: |R[8]| БОЛЬШЕ — телефон ГОРИЗОНТАЛЕН (ось +Y),
     * |R[8]| МЕНЬШЕ — телефон НАКЛОНЁН/вертикален (ось −Z). Исходный порог
     * `absR8 > 0.7` именно такой и был, гистерезис его не инвертирует:
     *  - |R[8]| > [FLAT_HIGH] — однозначно горизонтальный хват;
     *  - |R[8]| < [FLAT_LOW]  — однозначно вертикальный хват;
     *  - между ними — держим предыдущий выбор.
     */
    const val FLAT_LOW = 0.65

    /** Верхняя граница переходной зоны |R[8]| — см. [FLAT_LOW]. */
    const val FLAT_HIGH = 0.75

    /** Разрыв потока азимута, мс: после — сглаживание не применяется. */
    const val RESET_GAP_MS = 1_500L

    /** больший поворот за кадр, градусы — принимается без сглаживания. */
    const val MAX_JUMP_DEG = 90.0

    /**
     * Истинный азимут с гистерезисом выбора оси и угловым сглаживанием.
     *
     * Зачем: [trueAzimuth] переключается между осями +Y и −Z жёстко по
     * `absR8 > 0.7`. Оси ортогональны, поэтому при |R[8]| ≈ 0.7 (наклон ≈45°)
     * азимут скакал на ~90° в одну сторону и обратно — полевой симптом
     * «маяк то сзади, то спереди» при повороте.
     *
     * Что сделано:
     *  - ОСЬ выбирается ДИСКРЕТНО и запоминается ([AxisHold]): в переходной
     *    зоне держим предыдущий выбор, пока |R[8]| не выйдет за противоположную
     *    границу. Смешивание осей по весу t здесь неприменимо: среднее двух
     *    ортогональных направлений — это азимут, не соответствующий никакой
     *    реальной ориентации (гарантированная ошибка ~45° ровно в наклонном
     *    состоянии, где сейчас прыжок).
     *  - ГОТОВЫЙ азимут сглаживается угловым EMA по времени ([smoothAzimuth]):
     *    сглаживать надо результат, а не матрицу поворота.
     *
     * Состояние гистерезиса живёт в [AxisHold] у вызывающего кода: этот объект
     * — синглтон, поле внутри него разделилось бы между сессиями и тестами.
     *
     * @param rotationMatrix 9 элементов из SensorManager.getRotationMatrixFromVector
     * @param absR8          |R[8]| — косинус наклона
     * @param declinationDeg магнитное → истинный север, градусы
     * @param hold           состояние выбора оси (мутируется)
     * @param nowMs          время события, мс — для углового EMA
     * @param emaTauMs       постоянная времени сглаживания азимута, мс;
     *                       0 — сглаживание выключено
     */
    fun trueAzimuthHeld(
        rotationMatrix: FloatArray,
        absR8: Float,
        declinationDeg: Double,
        hold: AxisHold,
        nowMs: Long,
        emaTauMs: Double = 300.0,
    ): Double {
        val flat = chooseFlatAxis(absR8, hold.flatAxis)
        hold.flatAxis = flat
        val az = if (flat) flatAxisAzimuth(rotationMatrix, declinationDeg)
        else verticalAxisAzimuth(rotationMatrix, declinationDeg)
        return smoothAzimuth(az, hold, nowMs, emaTauMs)
    }

    /**
     * Азимут по горизонтальному хвату (ось +Y корпуса). Вынесен из [trueAzimuth]
     * без изменений математики — существующие тесты покрывают именно эти строки.
     */
    fun flatAxisAzimuth(rotationMatrix: FloatArray, declinationDeg: Double): Double {
        val east = rotationMatrix[1].toDouble()
        val north = rotationMatrix[4].toDouble()
        return normalize(Math.toDegrees(atan2(east, north)) + declinationDeg)
    }

    /** Азимут по вертикальному хвату «экраном к себе» (ось −Z корпуса). */
    fun verticalAxisAzimuth(rotationMatrix: FloatArray, declinationDeg: Double): Double {
        val east = -rotationMatrix[2].toDouble()
        val north = -rotationMatrix[5].toDouble()
        return normalize(Math.toDegrees(atan2(east, north)) + declinationDeg)
    }

    /**
     * Дискретный выбор оси с гистерезисом: в переходной зоне
     * ([FLAT_LOW], [FLAT_HIGH]) держим [prev], пока |R[8]| не выйдет за
     * противоположную границу.
     *
     * |R[8]| = cos(наклон): БОЛЬШЕ → телефон горизонтален (ось +Y),
     * МЕНЬШЕ → наклонён/вертикален (ось −Z).
     *
     * @return true — горизонтальный хват (ось +Y)
     */
    fun chooseFlatAxis(absR8: Float, prev: Boolean): Boolean = when {
        absR8.toDouble() > FLAT_HIGH -> true
        absR8.toDouble() < FLAT_LOW -> false
        else -> prev
    }

    /**
     * Угловой EMA азимута: сглаживается КОРОТКАЯ дуга (через ±180°), иначе
     * 359° → 1° дало бы 180° рывка. При первом вызове и при разрыве потока
     * (Δt > [RESET_GAP_MS]) значение не сглаживается, а принимается как есть —
     * иначе после «залипания» сенсора стрелка минутами ползла бы к правде.
     */
    fun smoothAzimuth(
        azDeg: Double,
        hold: AxisHold,
        nowMs: Long,
        emaTauMs: Double,
    ): Double {
        if (emaTauMs <= 0.0 || hold.smoothedDeg == null) {
            hold.smoothedDeg = azDeg
            hold.lastMs = nowMs
            return azDeg
        }
        val dtMs = (nowMs - hold.lastMs).coerceAtLeast(0L)
        if (dtMs > RESET_GAP_MS) {
            hold.smoothedDeg = azDeg
            hold.lastMs = nowMs
            return azDeg
        }
        // α = 1 − exp(−Δt/τ): сглаживание по ВРЕМЕНИ, а не по числу событий —
        // при просадке частоты кадров темп сглаживания не замедляется.
        val alpha = (1.0 - Math.exp(-dtMs / emaTauMs)).coerceIn(0.0, 1.0)
        val d = (azDeg - hold.smoothedDeg!! + 540.0) % 360.0 - 180.0
        // Slew-limit: поворот больше MAX_JUMP_DEG — это не шум, а смена
        // ориентации или скачок сенсора; принимаем сразу, без растягивания.
        if (abs(d) > MAX_JUMP_DEG) {
            hold.smoothedDeg = azDeg
        } else {
            hold.smoothedDeg = normalize(hold.smoothedDeg!! + alpha * d)
        }
        hold.lastMs = nowMs
        return hold.smoothedDeg!!
    }

    private fun normalize(deg: Double): Double = (deg % 360.0 + 360.0) % 360.0

    /**
     * Состояние выбора оси и сглаживания азимута. Мутируется [trueAzimuthHeld];
     * создаётся вызывающим кодом (в MainActivity) и живёт вместе с ним.
     */
    class AxisHold {
        /** Последний выбранный хват: true — горизонтальный (ось +Y). */
        var flatAxis: Boolean = true

        /** Сглаженный азимут, градусы; null — ещё не было ни одного замера. */
        var smoothedDeg: Double? = null

        /** Время предыдущего замера, мс. */
        var lastMs: Long = 0L

        fun reset() {
            flatAxis = true
            smoothedDeg = null
            lastMs = 0L
        }
    }
}