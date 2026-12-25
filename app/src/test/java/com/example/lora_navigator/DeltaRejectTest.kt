package com.example.lora_navigator

import com.example.loranav.core.LocSource
import com.example.loranav.core.MeshPosition
import com.example.loranav.core.MeshSample
import com.example.loranav.core.NavMode
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.OwnFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R3 (H1-фикс, дефекты D3/D4 полевого прогона 24.12): Δ-отклонение цели
 * при ЛЮБОМ возрасте позиции.
 *
 * Сценарий: маяк без GNSS-фиксации шлёт last-known координаты СТАРОГО
 * района со свежими RTC-часами (timeSec=now, sats=6) → accept() принимает
 * (age≈0), старый age>60 гейт блокировки GO_TO не срабатывал ВЕЧНО, пин/
 * красная линия рисовались на фантомной цели.
 *
 * Реализация R3 — НЕдеструктивная: Δ-серия копится в recompute() и читается
 * в точках потребления (goToBlocked, state.targetLat) — rejectCurrent() в
 * recompute() обнулил бы lastFix и счётчик никогда не дожил бы до порога.
 *
 * Log.w внутри движка на JVM — no-op; движок детерминирован при явных nowMs.
 */
class DeltaRejectTest {

    private val NODE = 0x1234ABCDL

    private fun ownFix(lat: Double, lon: Double, tsMs: Long, accM: Float = 5f) =
        OwnFix(lat = lat, lon = lon, accuracyM = accM, speedMps = 0f, tsMs = tsMs)

    private fun beaconPos(
        lat: Double,
        lon: Double,
        nowSec: Long,
        sats: Int = 6,
    ) = MeshPosition(
        lat = lat,
        lon = lon,
        altM = 0,
        timeSec = nowSec, // СВЕЖИЕ RTC-часы маяка без GNSS: age≈0 (суть H1)
        source = LocSource.LOCAL,
        sats = sats,
        precisionBits = 0,
    )

    private fun beaconSample(rssi: Int?, pos: MeshPosition?) = MeshSample(
        nodeNum = NODE,
        rssiDb = rssi,
        snr = 10.0,
        hops = 0,
        viaMqtt = false,
        portNum = 3, // POSITION_APP: реальный broadcast маяка с RSSI (5 = ROUTING_ACK отфильтровывается)
        position = pos,
        rxTimeSec = 1_700_000_000L,
        packetId = 1,
    )

    /**
     * D3: last-known координаты в ~1 км при сигнале S≈−60 дБм.
     * Геометрия (расчёт: distanceFrom(−60)=10 м, maxM=10·20+1000=1200 м >
     * 1000 м → кросс-валидация приёмов НЕ отсекает; predict(1000 м) ≈ −90 дБм,
     * S=−60 → Δ ≈ +60 дБ ≫ порога 15 дБ). Каждый пересчёт (recompute идёт
     * и на тике 1 Гц) инкрементит Δ-серию; после DELTA_FAIL_MAX цель
     * гасится НЕдеструктивно: state().targetLat=null при age≈0 (раньше
     * гейт age>60 с не срабатывал — фантомная цель жила вечно).
     */
    @Test
    fun freshRtcStaleCoordsSuppressedAtAnyAge() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        // H1-сценарий из полевых: мастер-калибровка (FIELD_FIT) есть —
        // Δ-тест точный, подавление по ANY-age разрешено (R3).
        e.calibration.isCalibrated = true
        e.calibration.calibrationSource = com.example.loranav.core.RssiCalibration.Source.FIELD_FIT
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 5_000L))
        // Маяк в ~1 км (Δlat 0.00905°) при rssi=−60 (S≈−60): кросс-валидация
        // приёмов пропускает (maxM ≈ 1.2 км > 1 км), но Δ ≈ +60 дБ ≫ порога.
        e.onSample(beaconSample(rssi = -60, pos = beaconPos(45.00905, 35.0, nowSec)), nowMs = t)
        assertNotNull("первый приём обязан пройти (age≈0, кросс-валидация не отсекает)", e.state().targetLat)

        // Тикиевое Δ-расхождение: серия копится по каждому пересчёту.
        var last = e.state()
        repeat(NavigatorEngine.DELTA_FAIL_MAX + 2) { i ->
            e.tick(nowMs = t + 1_000L + i * 1_000L)
            last = e.state()
        }
        assertTrue("Δ-серия обязана накопиться, факт ${last.deltaFailStreak}",
            last.deltaFailStreak >= NavigatorEngine.DELTA_FAIL_MAX)
        assertNull(
            "R3: Δ-серия гасит цель при ЛЮБОМ age (было: age>60 гейт)",
            last.targetLat,
        )
        assertFalse("после Δ-подавления режим не GO_TO", last.mode == NavMode.GO_TO)
    }

    /**
     * R3: ВОССТАНОВЛЕНИЕ цели пришедшей Δ-валидной позицией. После серии
     * фейлов пакет с малой дальностью (Δ в допуске) обнуляет серию — цель
     * снова видна (подавление недеструктивно: фикс никогда не стирался).
     */
    @Test
    fun validPositionAfterStreakRestoresTarget() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.calibration.isCalibrated = true
        e.calibration.calibrationSource = com.example.loranav.core.RssiCalibration.Source.FIELD_FIT
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 5_000L))
        // Фантомная цель ~1 км при rssi=−60 (см. свежий тест выше): Δ ≈ +60 дБ.
        e.onSample(beaconSample(rssi = -60, pos = beaconPos(45.00905, 35.0, nowSec)), nowMs = t)
        repeat(NavigatorEngine.DELTA_FAIL_MAX + 2) { i ->
            e.tick(nowMs = t + 1_000L + i * 1_000L)
        }
        assertNull("после Δ-серии цель подавлена", e.state().targetLat)

        // Δ-валидный пакет: маяк в ~200 м, rssi=−100 согласован с моделью
        // (predict(200м) ≈ −99 дБм, |Δ| < 15 дБ) → серия обнуляется,
        // цель снова видна (подавление недеструктивно: фикс не стирался).
        e.onSample(beaconSample(rssi = -100, pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t + 10_000L)
        val st = e.state()
        assertEquals("Δ-валидный пакет обнуляет серию", 0, st.deltaFailStreak)
        assertNotNull("Δ-валидная позиция восстанавливает цель", st.targetLat)
    }

    /**
     * Регрессия GO_TO: валидный фикс + согласованный сигнал → mode остаётся
     * GO_TO, Δ-серия не накапливается.
     */
    @Test
    fun consistentPositionStaysGoTo() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 5_000L))
        e.onSample(beaconSample(rssi = -100, pos = beaconPos(45.0016, 35.0, nowSec)), nowMs = t)
        e.tick(nowMs = t + 1_000L)
        val st = e.state()
        assertNotNull(st.targetLat)
        assertEquals(
            "Δ-мал (позиция согласована с сигналом) — GO_TO не блокируется. Факт: ${st.advice}",
            NavMode.GO_TO,
            st.mode,
        )
    }
}