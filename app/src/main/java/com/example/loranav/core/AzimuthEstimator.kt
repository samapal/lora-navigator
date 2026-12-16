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
     * Истинный азимут (0 = север, 90 = восток), градусы.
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
}