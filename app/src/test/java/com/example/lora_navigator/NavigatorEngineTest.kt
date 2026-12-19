package com.example.lora_navigator

import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Юнит-тесты NavigatorEngine: поведение, требующее реального движка
 * (маршрутизация сигнала в градиент, позиционная целостность и т.п.).
 *
 * Log.w внутри движка на JVM — no-op (android.util.Log не мокан),
 * движок полностью детерминирован при явных nowMs.
 */
class NavigatorEngineTest {

    /** Узел-маяк, который движок пеленгует. */
    private val NODE = 0x1234ABCDL

    private fun fix(lat: Double, lon: Double, tsMs: Long) =
        OwnFix(lat = lat, lon = lon, accuracyM = 5f, speedMps = 0f, tsMs = tsMs)

    /**
     * Прямой пакет от маяка: hops=0, не MQTT, ретрансляций нет.
     * rssi=−100, snr=10 → S = −100 − 10·log10(1+10^(−1)) ≈ −100.41.
     */
    private fun beaconSample(rssi: Int = -100, snr: Double = 10.0, pos: MeshPosition? = null) =
        MeshSample(
            nodeNum = NODE,
            rssiDb = rssi,
            snr = snr,
            hops = 0,
            viaMqtt = false,
            portNum = 5,
            position = pos,
            rxTimeSec = 1_700_000_000L,
            packetId = 1,
        )

    /**
     * T1: сэмплы градиента РАВНЫ сырым S (не медиане, не EMA).
     *
     * Полевой провал: gradient.add получал smoothedRssi (медиана+EMA по
     * времени, «хвост» минутами), и градиент систематически отста spatial от
     * текущей позиции — сдвиг 40–85 м. Теперь в окне обязаны лежать сырые S.
     */
    @Test
    fun gradientReceivesRawSignalLevels() {
        val e = NavigatorEngine()
        e.selectedNode = NODE

        // Первый фикс: origin ENU и одометрия.
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))

        val now = 2_000L
        var t = now
        // Пакеты с РАЗНЫМ сырым S; шаг фикса 20 м ≥ минимального шага одометрии.
        val levels = listOf(-100.0, -97.0, -94.0, -91.0)
        for ((i, expected) in levels.withIndex()) {
            t += 12_000L
            e.onOwnFix(fix(45.0000 + i * 0.00018, 35.0000, t))
            e.onSample(beaconSample(rssi = expected.toInt(), snr = 10.0), nowMs = t)
        }

        // snr=10 → S = rssi − 10·log10(1+10^(−1)) ≈ rssi − 0.41: сверяем
        // уровни градиента с сырыми S (EMA/медиана бы их исказили).
        val expectedLevels = levels.map { it - 10.0 * kotlin.math.log10(1.0 + Math.pow(10.0, -1.0)) }
        val got = e.gradientSampleLevels
        assertEquals(expectedLevels.size, got.size)
        for ((exp, act) in expectedLevels.zip(got)) {
            assertEquals(exp, act, 1e-6)
        }
        // Сырой S движок публиковал — последний из последовательности.
        assertEquals(expectedLevels.last(), e.rawS!!, 1e-6)
    }

    /**
     * Сырой S движок публикует БЕЗ сглаживания: EMA/медиана не касаются rawS.
     * (В UI «сырой X = список модулей в эфире в пределах одного пакета».)
     */
    @Test
    fun rawSIsNotSmoothed() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.onOwnFix(fix(45.0000, 35.0000, 1_000L))
        var t = 2_000L
        e.onSample(beaconSample(rssi = -100), nowMs = t)
        t += 12_000L
        e.onSample(beaconSample(rssi = -50), nowMs = t)
        // EMA ещё «тянула» бы к −100; rawS обязан быть последним сырым
        // S = −50 − 10·log10(1+10^(−1)) (snr=10 по умолчанию).
        assertEquals(-50.0 - 10.0 * kotlin.math.log10(1.1), e.rawS!!, 1e-3)
    }
}