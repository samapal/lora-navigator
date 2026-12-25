package com.example.loranav.core

import androidx.annotation.VisibleForTesting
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
     * |R[8]| МЕНЬШЕ — телефон НАКЛОНЁН/вертикален (ось −Z).
     *
     * @deprecated B1: ось выбирается по величине ГОРИЗОНТАЛЬНЫХ проекций осей
     * корпуса ([chooseFlatAxisByProjection]); |R[8]| — косинус наклона и не
     * говорит, какая ось «смотрит на цель» при хвате у груди. Оставлено для
     * логов (absR8 в «compass:») и совместимости тестов legacy-семантики.
     */
    @Deprecated("ось выбирается по проекции; |R[8]| — только диагностика")
    const val FLAT_LOW = 0.65

    /**
     * Верхняя граница переходной зоны |R[8]| — см. [FLAT_LOW].
     * @deprecated см. [FLAT_LOW].
     */
    @Deprecated("ось выбирается по проекции; |R[8]| — только диагностика")
    const val FLAT_HIGH = 0.75

    /**
     * Coefficient гистерезиса проекционного выбора оси (B1): ось сменяется
     * только когда её проекция выделяется в [PROJECTION_HYSTERESIS] раз.
     * 1.15 ≈ 8% запас: дребезг ±5–10% на наклоне ~45° ось не роняет, но
     * уверенный хват меняет её сразу.
     */
    const val PROJECTION_HYSTERESIS = 1.15

    /**
     * B5/C1: пониженный порог для режима деградации магнитометра
     * (`magnetOk = false`). При плохом магнитометре обе оси азимутально
     * плохи, поэтому живая смена оси (с прежним порогом 1.15) лучше
     * консервации ошибки: заморозка оси удерживала бы ВОЗМОЖНО неверную
     * ось всю длительность деградации. Валидность азимута при этом
     * обеспечивает magneticUnreliable в движке (бейдж/запрет скана),
     * а не заморозка выбора оси.
     */
    const val PROJECTION_HYSTERESIS_MAGNET_DEGRADED = 1.15

    /**
     * B5: порог «достоверной» смены хвата — проекции различаются в этом
     * раза больше. Только такой разрыв разрешает сменить ось ДО истечения
     * [MIN_AXIS_HOLD_MS] (человек действительно поменял положение тела,
     * а не шумит на наклоне ~45°). 1.7 ≈ тангаж <30° или >60°.
     */
    const val STRONG_AXIS_RATIO = 1.3

    /**
     * B5: минимальное время удержания выбранной оси, мс. Внутри окна
     * переключение запрещено, если проекции не разошлись в [STRONG_AXIS_RATIO]
     * раз. Цена — до 2.5 с задержки на честной смене хвата; выгода —
     * исчезают серии переключений, дающие ±90° офсеты.
     */
    const val MIN_AXIS_HOLD_MS = 600L

    /**
     * B5: проекция выбранной оси меньше этого — горизонтальное направление
     * оси не определено, азимут — шум ([AxisHold.azimuthTrusted] = false).
     */
    const val MIN_AXIS_PROJECTION = 0.3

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
        magnetOk: Boolean = true,
    ): Double {
        /* B1: выбор оси — по величине горизонтальных проекций осей корпуса,
           а не по |R[8]| (косинусу наклона). absR8 остаётся параметром для
           логов/совместимости и в выборе больше не участвует.
           B5: chooser получил монотонные часы, время последней смены оси
           и признак живого магнитометра (C1: при !magnetOk порог НЕ
           замирает, а снижается — заморозка оси консервировала бы ошибку). */
        val projY = kotlin.math.hypot(rotationMatrix[1].toDouble(), rotationMatrix[4].toDouble())
        val projZ = kotlin.math.hypot(rotationMatrix[2].toDouble(), rotationMatrix[5].toDouble())
        val chosen = hold.gripOverride ?: chooseFlatAxisByProjection(
            projY, projZ, hold.flatAxis, nowMs, hold.axisSwitchedAtMs, magnetOk,
        )
        if (chosen != hold.flatAxis && hold.gripOverride == null) {
            hold.axisSwitchedAtMs = nowMs
        }
        /* B5: gripOverride — решение пользователя, но азимут при вырожденной
           проекции выбранной оси ВСЁ РАВНО недостоверен: флаг считаем
           независимо от источника выбора оси, иначе «ХВАТ: плоский» при
           телефоне вертикально рисовал бы достоверную стрелку из шума. */
        hold.flatAxis = chosen
        hold.projY = projY
        hold.projZ = projZ
        val chosenProj = if (chosen) projY else projZ
        hold.azimuthTrusted = chosenProj >= MIN_AXIS_PROJECTION
        val az = if (chosen) flatAxisAzimuth(rotationMatrix, declinationDeg)
        else verticalAxisAzimuth(rotationMatrix, declinationDeg)
        return smoothAzimuth(az, hold, nowMs, emaTauMs)
    }

    /**
     * B1: проекционный выбор оси хвата.
     *
     * Горизонтальные проекции осей корпуса на плоскость ENU:
     *  - projY = |(R[1], R[4])| — ось +Y («куда смотрит экран сверху»);
     *  - projZ = |(R[2], R[5])| — ось −Z («сквозь крышку», хват у груди).
     *
     * СВОЙСТВО (зафиксировано property-тестом): оси матрицы поворота
     * ортогональны, поэтому max(projY, projZ) ≥ √0.5 ≈ 0.707 ВСЕГДА, при
     * любом наклоне — выбранная ось всегда хорошо обусловлена, а залипание
     * на оси с почти нулевой проекцией математически невозможно (в отличие
     * от legacy-выбора по |R[8]|, где при наклоне ~45° обе оси азимутально
     * плохи и гистерезис 0.65–0.75 мог удержать неверную — полевой офсет
     * ~45–90°).
     *
     * B5 (главная полевая правка 22.12): добавлены ВРЕМЕННОВОЙ гистерезис
     * и порог сильного разрыва. Раньше ось могла сменяться каждый кадр —
     * 44 переключения за сессию с ±90° скачками. Теперь:
     *  - ratio ≥ [STRONG_AXIS_RATIO] — смена НЕМЕДЛЕННАЯ (реально сменился хват);
     *  - ratio ≥ порог (1.5, либо 1.15 при !magnetOk — C1) И ось удержана
     *    дольше [MIN_AXIS_HOLD_MS] — смена разрешена;
     *  - иначе — держим prev.
     *
     * @param projY горизонтальная проекция оси +Y корпуса
     * @param projZ горизонтальная проекция оси −Z корпуса
     * @param prev текущая ось (true — плоский хват +Y)
     * @param nowMs монотонные часы события
     * @param axisSwitchedAtMs монотонные часы последней смены оси (0 — не было)
     * @param magnetOk жив ли магнитометр (C1: !magnetOk → порог ниже, а не заморозка)
     * @return true — горизонтальный хват (ось +Y)
     */
    fun chooseFlatAxisByProjection(
        projY: Double,
        projZ: Double,
        prev: Boolean,
        nowMs: Long = 0L,
        axisSwitchedAtMs: Long = 0L,
        magnetOk: Boolean = true,
    ): Boolean {
        val ratio = maxOf(projY, projZ) / maxOf(minOf(projY, projZ), 1e-6)
        val threshold =
            if (magnetOk) PROJECTION_HYSTERESIS else PROJECTION_HYSTERESIS_MAGNET_DEGRADED
        /* B5: смена возможна только ПРОТИВ текущей оси — «ratio ≥ порог»
           сам по себе не говорит, КАКАЯ ось лучше. Ошибка «!prev вместо
           prev» давала переключение каждый кадр при ratio < 1 (болтанка
           45°: 12 смен вместо 0) — полевой регресс. */
        val candidateFlat = projY > projZ
        if (candidateFlat == prev) return prev // текущая ось уже лучшая
        return when {
            ratio >= STRONG_AXIS_RATIO -> !prev
            ratio >= threshold ->
                if (nowMs - axisSwitchedAtMs >= MIN_AXIS_HOLD_MS) !prev else prev
            else -> prev
        }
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
     * Дискретный выбор оси с гистерезисом по |R[8]| (LEGACY).
     *
     * @deprecated B1: заменён на [chooseFlatAxisByProjection]. Оставлен для
     * существующих тестов legacy-семантики и диагностики.
     *
     * @return true — горизонтальный хват (ось +Y)
     */
    @Deprecated("B1: ось выбирается по проекции ([chooseFlatAxisByProjection])")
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
     *
     * B3: одиночные выбросы азимута >90° фильтруются через median-of-3 по сырому
     * азимуту. EMA получает только «устойчивые» значения, скачки >90° отбрасываются.
     */
    fun smoothAzimuth(
        azDeg: Double,
        hold: AxisHold,
        nowMs: Long,
        emaTauMs: Double,
    ): Double {
        // B3: фильтрация одиночных выбросов >90° через median-of-3 по сырому az.
        // Circular median: медиана круговых дельт от первого элемента буфера,
        // иначе [358, 1, 2] → линейная сортировка даёт 2.0 вместо 1.0.
        hold.rawBuffer.addLast(azDeg)
        while (hold.rawBuffer.size > 3) hold.rawBuffer.removeFirst()
        val rawMedian = if (hold.rawBuffer.size >= 3) {
            val base = hold.rawBuffer.first()
            val deltas = hold.rawBuffer.map { circularDelta(base, it) }.sorted()
            val medDelta = deltas[deltas.size / 2]
            normalize(base + medDelta)
        } else {
            azDeg  // пока буфер не накопился, берем сырое
        }

        if (emaTauMs <= 0.0 || hold.smoothedDeg == null) {
            hold.smoothedDeg = rawMedian
            hold.lastMs = nowMs
            return rawMedian
        }
        /* B3: nowMs — МОНОТОННОЕ время (elapsedRealtime). Прыжок назад
           (shouldn't happen, но при смене источника часов возможно) не должен
           замораживать EMA: dt<0 дал бы α=0 и стрелка встала бы навсегда —
           принимаем сырой az и перезапускаем отсчёт. */
        if (nowMs < hold.lastMs) {
            hold.smoothedDeg = azDeg
            hold.lastMs = nowMs
            return azDeg
        }
        val dtMs = nowMs - hold.lastMs
        if (dtMs > RESET_GAP_MS) {
            hold.smoothedDeg = rawMedian
            hold.lastMs = nowMs
            return rawMedian
        }
        // α = 1 − exp(−Δt/τ): сглаживание по ВРЕМЕНИ, а не по числу событий —
        // при просадке частоты кадров темп сглаживания не замедляется.
        val alpha = (1.0 - Math.exp(-dtMs / emaTauMs)).coerceIn(0.0, 1.0)
        val d = circularDelta(hold.smoothedDeg!!, rawMedian)
        // Slew-limit: поворот больше MAX_JUMP_DEG — это не шум, а смена
        // ориентации или скачок сенсора; принимаем сразу, без растягивания.
        if (abs(d) > MAX_JUMP_DEG) {
            hold.smoothedDeg = rawMedian
        } else {
            hold.smoothedDeg = normalize(hold.smoothedDeg!! + alpha * d)
        }
        hold.lastMs = nowMs
        return hold.smoothedDeg!!
    }

    private fun normalize(deg: Double): Double = (deg % 360.0 + 360.0) % 360.0

    /** Круговая дельта от fromDeg к toDeg в диапазоне [−180, +180]. */
    @VisibleForTesting
    internal fun circularDelta(fromDeg: Double, toDeg: Double): Double {
        val diff = (toDeg - fromDeg) % 360.0
        return when {
            diff > 180.0 -> diff - 360.0
            diff <= -180.0 -> diff + 360.0
            else -> diff
        }
    }

    /**
     * Состояние выбора оси и сглаживания азимута. Мутируется [trueAzimuthHeld];
     * создаётся вызывающим кодом (в сервисе) и живёт вместе с ним.
     */
    class AxisHold {
        /** Последний выбранный хват: true — горизонтальный (ось +Y). */
        var flatAxis: Boolean = true

        /**
         * B2: ручной override хвата (null = авто-выбор по проекции,
         * true = плоский хват +Y, false = хват у груди −Z). Устанавливается
         * командой Bridge.cmd("grip", "auto"/"flat"/"chest") — для случаев,
         * когда геометрия крепления пеленгатора известна и авто-выбор
         * ей проигрывает.
         */
        var gripOverride: Boolean? = null

        /** Сглаженный азимут, градусы; null — ещё не было ни одного замера. */
        var smoothedDeg: Double? = null

        /**
         * Время предыдущего замера, МС — МОНОТОННОЕ (elapsedRealtime,
         * event.timestamp/1_000_000). Wall-clock сюда передавать нельзя:
         * подкрутка часов заморозит или сорвёт EMA.
         */
        var lastMs: Long = 0L

        /** Последняя величина горизонтальной проекции оси +Y (диагностика). */
        var projY: Double = 0.0

        /** Последняя величина горизонтальной проекции оси −Z (диагностика). */
        var projZ: Double = 0.0

        /** Буфер сырых азимутов для median-of-3 (B3). */
        val rawBuffer: ArrayDeque<Double> = ArrayDeque()

        /**
         * B5: монотонные часы (elapsedRealtime) последней смены выбранной
         * оси; 0 — смены не было. Используется временным гистерезисом
         * [chooseFlatAxisByProjection]: внутри [MIN_AXIS_HOLD_MS] ось не
         * меняется, если проекции не разошлись в [STRONG_AXIS_RATIO] раз.
         */
        var axisSwitchedAtMs: Long = 0L

        /**
         * B5: достоверен ли текущий азимут — горизонтальная проекция
         * выбранной оси ≥ [MIN_AXIS_PROJECTION]. Ложь, когда atan2 считает
         * почти вырожденную проекцию (ось почти вертикальна для хвата).
         * Читается сервисом для лога и проброса недостоверности в UI.
         */
        var azimuthTrusted: Boolean = true

        fun reset() {
            flatAxis = true
            smoothedDeg = null
            lastMs = 0L
            rawBuffer.clear()
            axisSwitchedAtMs = 0L
            azimuthTrusted = true
        }
    }
}