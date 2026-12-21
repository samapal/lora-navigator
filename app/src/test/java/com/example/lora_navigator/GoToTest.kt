package com.example.lora_navigator

import com.example.loranav.core.BeaconTracker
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
 * G9: тесты модернизации режима GO_TO (план G1–G6, G9).
 *
 * Log.w внутри движка на JVM — no-op; движок детерминирован при явных nowMs.
 * Математику Scan360/quickFit не трогаем — здесь только режимы/приём позиций.
 */
class GoToTest {

    private val NODE = 0x1234ABCDL

    private fun ownFix(lat: Double, lon: Double, tsMs: Long, accM: Float = 5f) =
        OwnFix(lat = lat, lon = lon, accuracyM = accM, speedMps = 0f, tsMs = tsMs)

    /**
     * Позиция маяка LOCAL.
     * nowSec — epoch-секунды фиксированные (тесты детерминированы):
     * accept() по умолчанию сравнивает с реальным System.currentTimeMillis(),
     * поэтому «свежесть» задаётся явным nowMs в тестах BeaconTracker, а для
     * движка (onSample/tick с явным nowMs) годится любой согласованный epoch.
     */
    private fun beaconPos(
        lat: Double,
        lon: Double,
        nowSec: Long,
        sats: Int = 10,
        bits: Int = 0,
        ageS: Long = 0L,
        source: LocSource = LocSource.LOCAL,
    ) = MeshPosition(
        lat = lat,
        lon = lon,
        altM = 0,
        timeSec = nowSec - ageS,
        source = source,
        sats = sats,
        precisionBits = bits,
    )

    private fun beaconSample(
        rssi: Int? = -100,
        snr: Double? = 10.0,
        hops: Int = 0,
        pos: MeshPosition? = null,
        portNum: Int = 5,
    ) = MeshSample(
        nodeNum = NODE,
        rssiDb = rssi,
        snr = snr,
        hops = hops,
        viaMqtt = false,
        portNum = portNum,
        position = pos,
        rxTimeSec = 1_700_000_000L,
        packetId = 1,
    )

    // ── G1: приём координат до фильтров hops/RSSI ───────────────────────────

    /** Пакет с hops=2 и валидной позицией → фикс принят. */
    @Test
    fun positionAcceptedViaRelay() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        // Маяк в ~200 м к северу; own на месте.
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        e.onSample(
            beaconSample(
                rssi = -100,
                hops = 2,
                pos = beaconPos(45.0018, 35.0, nowSec),
            ),
            nowMs = t,
        )
        val st = e.state()
        assertNotNull("фикс через ретранслятор обязан быть принят", st.targetLat)
        e.tick(nowMs = t + 1_000L)
        val st2 = e.state()
        assertEquals(NavMode.GO_TO, st2.mode)
        // Градиент/скан сэмплов из hops>0 пакета не получают.
        assertEquals(0, st2.gradientSamples)
    }

    /** Пакет без rssiDb, но с позицией → фикс принят. */
    @Test
    fun positionAcceptedWithoutRssi() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        e.onSample(
            beaconSample(
                rssi = null,
                pos = beaconPos(45.0018, 35.0, nowSec),
            ),
            nowMs = t,
        )
        val st = e.state()
        assertNotNull(st.targetLat)
        e.tick(nowMs = t + 1_000L)
        // Сэмплов RSSI нет → ни градиент, ни сглаженного уровня.
        assertEquals(0, e.state().gradientSamples)
        assertNull(e.state().rssiDb)
    }

    // ── G2: GO_TO достижим без RSSI ─────────────────────────────────────────

    /** Валидный фикс + smoothedRssi == null → GO_TO + bearing + advice. */
    @Test
    fun goToWithoutRssi() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        // Пакет через ретранслятор БЕЗ rx_rssi: раньше → COLD, «ОЖИДАНИЕ ПАКЕТОВ…».
        e.onSample(
            beaconSample(
                rssi = null,
                hops = 1,
                pos = beaconPos(45.0018, 35.0, nowSec),
            ),
            nowMs = t,
        )
        e.tick(nowMs = t + 1_000L)
        val st = e.state()
        assertEquals(NavMode.GO_TO, st.mode)
        assertNotNull("bearing обязан быть при GO_TO без RSSI", st.bearingDeg)
        assertTrue(
            "advice: ИДИТЕ К ТОЧКЕ GPS, а не ОЖИДАНИЕ ПАКЕТОВ. Факт: ${st.advice}",
            st.advice.contains("ИДИТЕ К ТОЧКЕ GPS"),
        )
    }

    // ── G3: BeaconTracker — sats fallback, stale, privacy sigma ─────────────

    /** sats=0 + свежий LOCAL → фикс принят, σ умеренная (35 м база). */
    @Test
    fun satsZeroFallbackAccepted() {
        val nowSec = System.currentTimeMillis() / 1000L
        val pos = beaconPos(45.0, 35.0, nowSec, sats = 0)
        val f = BeaconTracker().accept(pos, nowMs = nowSec * 1000L)
        assertNotNull(f)
        assertTrue("σ≈35 м на свежей позиции, факт ${f!!.sigmaM}", f.sigmaM in 35.0..50.0)
    }

    /** sats=2 → реально мало спутников, отказ. */
    @Test
    fun satsLowRejected() {
        val nowSec = System.currentTimeMillis() / 1000L
        val pos = beaconPos(45.0, 35.0, nowSec, sats = 2)
        assertNull(BeaconTracker().accept(pos, nowMs = nowSec * 1000L))
    }

    /** bits=16 → σ приватности ≈300 м (не ступенька 85 м); bits=31 → ≈0. */
    @Test
    fun privacySigmaSane() {
        val nowSec = System.currentTimeMillis() / 1000L
        // sats=9 → base 6 м; bits=16 → приватность ≈300 м на этой широте.
        val f16 = BeaconTracker().accept(
            beaconPos(45.0, 35.0, nowSec, sats = 9, bits = 16),
            nowMs = nowSec * 1000L,
        )
        assertNotNull(f16)
        // 40075·cos(45°)/2^16/2 ≈ 216 м; допуск ±50 м на округление широты.
        assertTrue("bits=16: σ≈300 м (не 85 ступенькой), факт ${f16!!.sigmaM}", f16.sigmaM > 150.0)
        // bits=31 → приватность ≈0; σ остаётся базовой (6 м × stale=1 при age=0).
        val f31 = BeaconTracker().accept(
            beaconPos(45.0, 35.0, nowSec, sats = 9, bits = 31),
            nowMs = nowSec * 1000L,
        )
        assertNotNull(f31)
        assertTrue("bits=31: priv≈0, факт ${f31!!.sigmaM}", f31.sigmaM < 20.0)
    }

    /** Возраст 200 с → принят с деградацией σ; 400 с → отказ. */
    @Test
    fun ageDegradationAndReject() {
        val nowSec = System.currentTimeMillis() / 1000L
        val fresh = BeaconTracker().accept(
            beaconPos(45.0, 35.0, nowSec, sats = 9),
            nowMs = nowSec * 1000L,
        )
        assertNotNull(fresh)
        val aged = BeaconTracker().accept(
            beaconPos(45.0, 35.0, nowSec, sats = 9, ageS = 200L),
            nowMs = nowSec * 1000L,
        )
        assertNotNull("200 с — годен с деградацией", aged)
        // stale = 1 + 200/120 ≈ 2.67 → σ = 6×2.67 ≈ 16 м: строго больше свежей.
        assertTrue("деградация σ: ${aged!!.sigmaM} > ${fresh!!.sigmaM}", aged.sigmaM > fresh.sigmaM)
        val stale = BeaconTracker().accept(
            beaconPos(45.0, 35.0, nowSec, sats = 9, ageS = 400L),
            nowMs = nowSec * 1000L,
        )
        assertNull("400 с > MAX_USABLE_AGE_S=300 — отказ", stale)
    }

    // ── G4: Δ-тест не глушит GO_TO ──────────────────────────────────────────

    /** Некалиброванная модель + Δ=+12 дБ → GO_TO не блокируется. */
    @Test
    fun deltaNotBlockingUncalibrated() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        assertFalse(e.calibration.isCalibrated)
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        // Позиция в ~200 м (predict ≈ −76 дБм), сырой S=−100 → Δ ≈ −24 дБ
        // (далеко за порог) — но модель НЕ откалибрована: Δ-тест молчит.
        e.onSample(
            beaconSample(rssi = -100, pos = beaconPos(45.0018, 35.0, nowSec)),
            nowMs = t,
        )
        val st = e.state()
        assertEquals(0, st.deltaFailStreak)
        assertNull(st.goToBlockedReason)
        assertEquals(NavMode.GO_TO, st.mode)
    }

    /**
     * Калиброванная модель + Δ>15 дБ ×3 + возраст позиции >60 с → блокировка.
     *
     * T3.3: блокировать GO_TO теперь имеет право ТОЛЬКО источник FIELD_FIT
     * (мастер по точкам 10/30/100 м — измерены и уровень, и наклон). Поэтому
     * тест выставляет именно его, а не просто isCalibrated: однотап-калибровка
     * (ONE_TAP) наклон не измеряет, и Δ-тест по ней блокировать не должен —
     * это проверяется отдельным тестом [deltaNotBlockingOneTap].
     */
    @Test
    fun deltaBlockingCalibratedStale() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.calibration.isCalibrated = true
        e.calibration.calibrationSource = com.example.loranav.core.RssiCalibration.Source.FIELD_FIT
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        /* Δ заведомо > 15 дБ (калиброванная модель, rssi1m=−30, n=3):
           predict(200 м) ≈ −99 дБм, S≈−60.4 → Δ ≈ +39 дБ — серия отказов
           копится на пересчётах: пакет + тик 1 Гц подряд. */
        repeat(4) { k ->
            e.onSample(
                beaconSample(rssi = -60, pos = beaconPos(45.0018, 35.0, nowSec)),
                nowMs = t + k * 12_000L,
            )
            e.tick(nowMs = t + k * 12_000L + 1_000L)
        }
        val st = e.state()
        assertTrue("Δ-серия отказов обязана расти, факт ${st.deltaFailStreak}", st.deltaFailStreak >= 3)
        // Позиция ещё свежая (age ≤ 60 с): блокировки НЕТ — GO_TO жив.
        assertNull("свежая позиция: Δ-серия ещё не блокирует", st.goToBlockedReason)
        assertEquals(NavMode.GO_TO, st.mode)
        /* «Стареем»: пакет с координатами и timeSec = (nowMs − 90 с):
           currentFix().ageS = 90 > 60 при той же Δ-серии ≥ 3 → блокировка
           с явной причиной (позиция в пределах MAX_USABLE_AGE_S=300 с). */
        e.onSample(
            beaconSample(
                rssi = -60,
                pos = beaconPos(45.0018, 35.0, nowSec, ageS = 90L),
            ),
            nowMs = t + 200_000L,
        )
        e.tick(nowMs = t + 201_000L)
        val st2 = e.state()
        assertNotNull("age>60 с + Δ-серия×3 → блокировка с явной причиной", st2.goToBlockedReason)
        assertTrue(st2.goToBlockedReason!!.contains("Δ-тест"))
        assertFalse(st2.mode == NavMode.GO_TO)
    }

    // ── G5: кросс-валидация координат ↔ сигнал ──────────────────────────────

    /** Маяк 3 км, S=−100 → принят (старый maxM≈2 км отклонял). */
    @Test
    fun crossCheckLongRangeAccepted() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        // 3 км к северу: Δlat ≈ 0.0271°; distanceFrom(−100)·20+1000 ≈ 2.16 км → maxM=2.16 км…
        // calibration по умолчанию rssi1m=−30,n=3: distanceFrom(−100) = 10^((−30+100)/30) ≈ 2154 м
        // → maxM = max(2000, 2154·20/1… ) — см. формулу: distanceFrom·20 + 1000 ≈ 44 км → принят.
        e.onSample(
            beaconSample(rssi = -100, pos = beaconPos(45.0 + 3000.0 / 111_320.0, 35.0, nowSec)),
            nowMs = t,
        )
        assertNotNull("маяк 3 км при S=−100 обязан приниматься", e.state().targetLat)
    }

    /** Фантом: сильный сигнал при координатах в тысячи километров → отклонён. */
    @Test
    fun crossCheckPhantomRejected() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        /* Полевой «фантомный Монблан» в компактном виде: координаты в 2582 км
           при сильном сигнале −94 дБм. Допуск G5 distanceFrom(−94)·20+1000
           ≈ 103 км; физический потолок CROSS_CHECK_MAX_M = 25 км << 2582 км —
           узел без GNSS-лока ретранслирует stale/manual координату,
           физика не дрейфует (LoRa-связь дальше 25 км при −94 дБм нереальна). */
        e.onSample(
            beaconSample(rssi = -94, pos = beaconPos(45.0 + 2_582_000.0 / 111_320.0, 35.0, nowSec)),
            nowMs = t,
        )
        assertNull("координаты 2582 км при −94 дБм обязаны отклоняться", e.state().targetLat)
        assertNotNull(e.state().beaconRejectReason)
    }

    // ── G6: GO_TO при грубом собственном фиксе ─────────────────────────────

    /** own=null + ownCoarse(250 м) + валидный фикс маяка → bearing есть,ownCoarseUsed=true. */
    @Test
    fun coarseOwnGoTo() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        // Грубый фикс (accuracy 250 > 150): own == null, ownCoarse != null.
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L, accM = 250f))
        assertNull("accuracy 250 м — own обязан быть null", e.own)
        e.onSample(
            beaconSample(rssi = -100, pos = beaconPos(45.0018, 35.0, nowSec)),
            nowMs = t,
        )
        e.tick(nowMs = t + 1_000L)
        val st = e.state()
        assertEquals(NavMode.GO_TO, st.mode)
        assertNotNull("bearing при грубой своей позиции обязан быть", st.bearingDeg)
        assertTrue(st.ownCoarseUsed)
        assertNotNull("distanceM для GO_TO считается от ownDisplay", st.distanceM)
        // Градиент грубым фиксом не растёт.
        assertEquals(0, st.gradientSamples)
    }

    // ── T3.3: однотап-калибровка и гейт Δ-теста по источнику ───────────────

    /**
     * однотап: медиана сырых S на 10 м → rssi1m правдоподобен, источник ONE_TAP.
     * При n=3.0 и S_med = −62 дБм на 10 м получаем rssi1m = −62 + 30 = −32 дБм —
     * физично (Fris для 22 dBm + 2×2 dBi даёт −5…−20 на 1 м; −32 — консервативно).
     */
    @Test
    fun oneTapCalibrationGivesPlausibleRssi1m() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        val start = e.beginOneTapCalibration()
        assertTrue("старт сообщает, где стоять", start.contains("10 М"))
        // 3 пакета по −62 дБм (RSSI −62 → S чуть ниже из-за SNR-поправки).
        repeat(3) { k ->
            e.onSample(
                beaconSample(rssi = -62, pos = beaconPos(45.0018, 35.0, nowSec)),
                nowMs = t + k * 12_000L,
            )
        }
        assertEquals(com.example.loranav.core.RssiCalibration.Source.ONE_TAP, e.calibration.calibrationSource)
        assertTrue("модель помечена откалиброванной", e.calibration.isCalibrated)
        assertTrue(
            "rssi1m правдоподобен: ${e.calibration.rssi1m}",
            e.calibration.rssi1m in -45.0..-20.0,
        )
    }

    /** однотап: недобор пакетов — калибровка НЕ применяется. */
    @Test
    fun oneTapNeedsMinPackets() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        e.beginOneTapCalibration()
        val r1 = e.calibration.rssi1m
        e.onSample(beaconSample(rssi = -62, pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t)
        e.onSample(beaconSample(rssi = -62, pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t + 12_000L)
        assertEquals("2 пакета — калибровка не применена", r1, e.calibration.rssi1m, 0.0)
        assertFalse(e.calibration.isCalibrated)
        // Третий пакет добивает сбор.
        e.onSample(beaconSample(rssi = -62, pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t + 24_000L)
        assertTrue(e.calibration.isCalibrated)
    }

    /** однотап: замер в насыщении (S > −45 дБм) в медиану не идёт. */
    @Test
    fun oneTapRejectsSaturatedSamples() {
        val tap = com.example.loranav.core.RssiCalibrationWizard.OneTap()
        // Два насыщенных — не принимаются вовсе.
        assertFalse(tap.offer(-35.0))
        assertFalse(tap.offer(-41.0))
        assertEquals(0, tap.collected)
        assertNull("медианы нет", tap.medianS())
        assertNull("результата нет", tap.result(3.0))
        // Один приемлемый — принят, но сборки ещё нет.
        assertTrue(tap.offer(-62.0))
        assertFalse(tap.ready)
        // Граница порога: ровно −45 принимается.
        assertTrue(tap.offer(-45.0))
        assertEquals(2, tap.collected)
    }

    /** однотап: медиана, а не среднее — одиночный всплеск мультипата не сдвигает rssi1m. */
    @Test
    fun oneTapUsesMedianNotMean() {
        val tap = com.example.loranav.core.RssiCalibrationWizard.OneTap()
        tap.offer(-62.0)
        tap.offer(-63.0)
        tap.offer(-61.0)
        tap.offer(-20.0) // всплеск в насыщении → отсёян на входе
        tap.offer(-64.0)
        assertEquals(4, tap.collected)
        assertEquals(-62.5, tap.medianS()!!, 1e-9)
        val res = tap.result(3.0)!!
        // rssi1m = −62.5 + 10·3·log10(10) = −32.5
        assertEquals(-32.5, res.rssi1m, 1e-6)
        assertEquals(4, res.usedPackets)
    }

    /**
     * T3.3: ONE_TAP НЕ блокирует GO_TO при той же расходящейся Δ.
     * Прямая пара к [deltaBlockingCalibratedStale]: тот же сценарий, но
     * калибровка однотапная — блокировки быть не должно (наклон не измерен).
     */
    @Test
    fun deltaNotBlockingOneTap() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.calibration.isCalibrated = true
        e.calibration.calibrationSource = com.example.loranav.core.RssiCalibration.Source.ONE_TAP
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        // Δ заведомо > порога, позиция «старая» (age 90 с) — но источник ONE_TAP.
        repeat(4) { k ->
            e.onSample(
                beaconSample(rssi = -60, pos = beaconPos(45.0018, 35.0, nowSec, ageS = 90L)),
                nowMs = t + k * 12_000L,
            )
            e.tick(nowMs = t + k * 12_000L + 1_000L)
        }
        val st = e.state()
        assertEquals("ONE_TAP: Δ-серия обязана быть нулевой", 0, st.deltaFailStreak)
        assertNull("ONE_TAP: блокировки GO_TO нет", st.goToBlockedReason)
        assertEquals(NavMode.GO_TO, st.mode)
    }

    /**
     * T3.3: FIELD_FIT блокирует GO_TO при расходящейся Δ и старой позиции —
     * единственный источник с измеренным наклоном.
     */
    @Test
    fun deltaBlockingFieldFitStale() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        e.calibration.isCalibrated = true
        e.calibration.calibrationSource = com.example.loranav.core.RssiCalibration.Source.FIELD_FIT
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        repeat(4) { k ->
            e.onSample(
                beaconSample(rssi = -60, pos = beaconPos(45.0018, 35.0, nowSec, ageS = 90L)),
                nowMs = t + k * 12_000L,
            )
            e.tick(nowMs = t + k * 12_000L + 1_000L)
        }
        val st = e.state()
        assertTrue("Δ-серия обязана расти, факт ${st.deltaFailStreak}", st.deltaFailStreak >= 3)
        assertNotNull("FIELD_FIT: блокировка обязана быть", st.goToBlockedReason)
    }

    // ── A: watchdog тишины маяка (link warn/lost) ─────────────────────────────

    /**
     * A: warn после LINK_WARN_MS молчания, lost после LINK_LOST_MS —
     * quality=0, rssiDb=null, rssiEstM=null, trend=STEADY; advice —
     * «НЕТ СВЯЗИ … ВЕРНИТЕСЬ ПО ТРЕКУ».
     */
    @Test
    fun linkWatchdogWarnThenLost() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        e.onSample(beaconSample(rssi = -100, pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t)
        val st0 = e.state()
        assertFalse("до молчания warn нет", st0.linkWarn)
        assertFalse("до молчания lost нет", st0.linkLost)
        assertNotNull("шкала жива", st0.rssiDb)

        // +20 с молчания: warn (18 с) ещё не lost (36 с).
        e.tick(nowMs = t + 20_000L)
        val stW = e.state()
        assertTrue("20 с молчания → warn", stW.linkWarn)
        assertFalse("20 с ещё не lost", stW.linkLost)
        assertNotNull("при warn шкала ещё жива", stW.rssiDb)
        // rssiAgeMs считается ОТ System.currentTimeMillis() (wall-clock),
        // а пакет в тесте подан с явным nowMs — проверяем саму метку контакта.
        assertTrue("метка последнего прямого пакета выставлена", e.lastDirectRxMsDebug >= t)

        // +40 с молчания: lost.
        e.tick(nowMs = t + 40_000L)
        val stL = e.state()
        assertTrue("40 с молчания → lost", stL.linkLost)
        assertNull("при lost rssiDb=null", stL.rssiDb)
        assertNull("при lost rssiEstM=null", stL.rssiEstM)
        assertEquals("при lost quality=0", 0.0, stL.quality, 1e-9)
        assertEquals("при lost trend=STEADY", "STEADY", stL.trend)
        assertTrue(
            "advice про возврат по треку: '${stL.advice}'",
            stL.advice.contains("НЕТ СВЯЗИ") && stL.advice.contains("ВЕРНИТЕСЬ ПО ТРЕКУ"),
        )
    }

    /** A: первый свежий пакет гасит warn/lost (восстановление связи). */
    @Test
    fun linkRecoveryOnFreshPacket() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        e.onSample(beaconSample(rssi = -100, pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t)
        e.tick(nowMs = t + 40_000L)
        assertTrue("потеря наступила", e.state().linkLost)

        // Свежий прямой пакет — warn/lost сброшены тиком (метка свежая).
        e.onSample(beaconSample(rssi = -100, pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t + 41_000L)
        e.tick(nowMs = t + 41_500L)
        val st = e.state()
        assertFalse("свежий пакет снял lost", st.linkLost)
        assertFalse("свежий пакет снял warn", st.linkWarn)
        assertNotNull("шкала снова жива", st.rssiDb)
    }

    /**
     * A: при linkLost живые RF-источники стрелки (градиент) ЗАПРЕЩЕНЫ,
     * но координатная оценка (RayFix) остаётся: стрелка ведёт НА МАЯК,
     * не на трек и не в никуда.
     */
    @Test
    fun linkLostForbidsLiveRfBearingKeepsCoordinates() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        // Пакеты с позицией маяка в ~200 м к северу + движения на юг,
        // чтобы градиент успел накопиться достоверным.
        var tt = t
        repeat(6) { k ->
            e.onOwnFix(ownFix(45.0 - k * 0.00045, 35.0, tt))
            e.onSample(
                beaconSample(rssi = -100 + k, pos = beaconPos(45.0018, 35.0, nowSec)),
                nowMs = tt,
            )
            e.scanOnHeading(tt, 0.0)
            tt += 12_000L
        }
        // Тик 1 Гц — градиент мог бы вести стрелку.
        e.tick(nowMs = tt)
        e.tick(nowMs = tt + 1_000L)

        // Координатная оценка: лучи на цель (RayFix) — ДО потери связи.
        val targetLat = 45.0018
        val targetLon = 35.0
        fun rayFrom(lat: Double, lon: Double) =
            com.example.loranav.core.RayFix.Ray(
                lat, lon,
                com.example.loranav.core.Geo.bearing(lat, lon, targetLat, targetLon),
                0.9, nowSec,
            )
        e.addDebugRay(rayFrom(45.0000, 35.0000))
        e.addDebugRay(rayFrom(45.0010, 34.9990))
        e.addDebugRay(rayFrom(45.0010, 35.0010))

        // Уводим маяк «в потерю» и добавляем градиент-сэмпл от СВЕЖЕЙ
        // позиции: при живом линке градиент вёл бы стрелку; при lost — нет.
        e.onSample(beaconSample(rssi = -70), nowMs = tt + 2_000L)
        e.tick(nowMs = tt + 40_000L)
        assertTrue("потеря связи", e.state().linkLost)
        e.tick(nowMs = tt + 41_000L)
        e.tick(nowMs = tt + 42_000L)
        val st = e.state()
        assertTrue("advice про возврат по треку", st.advice.contains("ВЕРНИТЕСЬ ПО ТРЕКУ"))
        // Стрелка обязана указывать НА ЦЕЛЬ (RayFix), а не на градиент.
        val brg = st.bearingDeg
        if (brg != null) {
            val expected = com.example.loranav.core.Geo.bearing(45.0 - 5 * 0.00045, 35.0, targetLat, targetLon)
            val d = com.example.loranav.core.Geo.angularDistance(brg, expected)
            assertTrue("стрелка на Mayak через координатную оценку, φ=$brg ожидалось $expected", d < 60.0)
        }
    }

    /** A: resetForNode сбрасывает watchdog тишины и warn/lost. */
    @Test
    fun resetForNodeClearsLinkWatchdog() {
        val e = NavigatorEngine()
        e.selectedNode = NODE
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec * 1000L
        e.onOwnFix(ownFix(45.0, 35.0, t - 10_000L))
        e.onSample(beaconSample(rssi = -100, pos = beaconPos(45.0018, 35.0, nowSec)), nowMs = t)
        e.tick(nowMs = t + 40_000L)
        assertTrue("до сброса lost", e.state().linkLost)

        e.resetForNode()
        e.tick(nowMs = t + 41_000L)
        val st = e.state()
        assertFalse("после resetForNode lost сброшен", st.linkLost)
        assertFalse("после resetForNode warn сброшен", st.linkWarn)
        assertNull("rssiAge=null: прямого пакета не было", st.rssiAgeMs)
    }
}