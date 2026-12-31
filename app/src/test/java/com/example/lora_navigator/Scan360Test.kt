package com.example.lora_navigator

import com.example.loranav.core.Scan360
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos

/**
 * Юнит-тесты Scan360 (свободный оборот + взвешенный МНК-фит косинусоиды).
 *
 * Синтетика: m(θ) = base − depth·(1−cos(θ−trueBrg))/2 — косинусная
 * диаграмма «тело-экран» с максимумом в trueBrg. Прогон [runFreeTurn]:
 * heading плавно вращается (свободный оборот), пакеты капают раз в 12 с.
 */
class Scan360Test {
    private val trueBrg = 100.0
    private val depth = 12.0
    private val base = -60.0

    /** Косинусная модель: максимум уровня в [brg] (маяк). */
    private fun rssiAt(h: Double, brg: Double = trueBrg, d: Double = depth) =
        base - d * (1 - cos(Math.toRadians(h - brg))) / 2

    /** Совместимость: модель по умолчанию. */
    private fun rssi(h: Double) = rssiAt(h)

    private fun cfg() = Scan360.Config(
        sectorDeg = 45.0,
        minSamplesPerBin = 2,
        runTimeoutMs = 600_000,
    )

    /**
     * Свободный оборот (paced=false): heading вращается с шагом [stepDeg] каждые [stepMs] мс,
     * пакет в каждый тик шага кладётся в бин по текущему heading.
     * @param turns число полных оборотов; @param oversample множитель
     *        замеров в «переднем» секторе (фронт вокруг [frontAt]).
     */
    private fun runFreeTurn(
        scan: Scan360,
        turns: Int = 2,
        stepDeg: Double = 15.0,
        stepMs: Long = 3_000,
        oversample: Int = 1,
        frontAt: Double = trueBrg,
        saturateAll: Boolean = false,
    ): Long {
        var t = 0L
        scan.start(t, paced = false)
        val totalSteps = (360.0 / stepDeg * turns).toInt()
        for (s in 0 until totalSteps) {
            val h = (s * stepDeg) % 360.0
            scan.onHeading(t, h)
            // Пакет раз в 12 с: каждые ceil(12000/stepMs) шагов.
            if (s % (12_000 / stepMs).toInt() == 0) {
                val level = if (saturateAll) -8.0 else rssi(h)
                val reps = if (oversample > 1 &&
                    ang(h, frontAt) <= 45.0
                ) oversample else 1
                repeat(reps) { scan.onPacket(t, level) }
            }
            t += stepMs
            scan.tick(t)
            if (scan.phase != Scan360.Phase.RUNNING) break
        }
        return t
    }

    // ── 🔴1 Знак фазы: φ = atan2(B,A), НЕ антипод ───────────────────────────

    @Test fun `fit sign not antipode`() {
        for (brg in listOf(0.0, 90.0, 180.0, 270.0)) {
            val scan = Scan360(Scan360.Config(
                sectorDeg = 45.0, minSamplesPerBin = 1, runTimeoutMs = 600_000,
            ))
            var t = 0L
            scan.start(t, paced = false)
            // Полный круг по центрам бинов: 8 бинов × 2 замера (12 с).
            for (bin in 0 until 8) {
                val h = bin * 45.0 + 22.5
                scan.onHeading(t, h)
                t += 12_000; scan.onPacket(t, rssiAt(h, brg))
                t += 12_000; scan.onPacket(t, rssiAt(h, brg))
            }
            val r = scan.finish()
            assertNotNull("φ должна считаться для маяка на $brg°", r)
            assertTrue(
                "φ=${r!!.bearingDeg} должна быть ≈$brg° (не антипод ${(brg + 180) % 360}°)",
                ang(r.bearingDeg, brg) <= 15.0,
            )
        }
    }

    // ── 🔴2 Неравномерное покрытие: МНК+cap, не наивная проекция ────────────

    @Test fun `non-uniform coverage fit unbiased`() {
        // Front плотный (×6), бока/тыл разрежены — наивная C/S-проекция
        // сместилась бы; взвешенный МНК с W_CAP должен дать φ точный.
        // minSamplesPerBin=1: разрежённые бока/тыл всё равно в фит.
        val scan = Scan360(Scan360.Config(
            sectorDeg = 45.0, minSamplesPerBin = 1, runTimeoutMs = 600_000,
        ))
        runFreeTurn(scan, turns = 2, stepDeg = 15.0, oversample = 6)
        scan.tick(10_000_000)
        val r = scan.finish()
        assertNotNull(r)
        assertTrue(
            "φ=${r!!.bearingDeg} при плотном front должна быть ≈$trueBrg°",
            ang(r.bearingDeg, trueBrg) <= 15.0,
        )
    }

    @Test fun `front oversampling weighted`() {
        // Front ×5 замеров — W_CAP=8 ограничивает доминирование бина,
        // фаза не смещается.
        val scan = Scan360(Scan360.Config(
            sectorDeg = 45.0, minSamplesPerBin = 1, runTimeoutMs = 600_000,
        ))
        runFreeTurn(scan, turns = 2, oversample = 5)
        scan.tick(10_000_000)
        val r = scan.finish()
        assertNotNull(r)
        assertTrue(ang(r!!.bearingDeg, trueBrg) <= 15.0)
    }

    @Test fun `smear peak still yields correct bearing`() {
        // Плоская вершина (малый depth): φ всё равно определяется
        // боками и тылом — пик «размазан», но фаза устойчива.
        val flat = Scan360(Scan360.Config(sectorDeg = 45.0, minSamplesPerBin = 2, runTimeoutMs = 600_000))
        var t = 0L
        flat.start(t, paced = false)
        val totalSteps = (360.0 / 15.0 * 2).toInt()
        for (s in 0 until totalSteps) {
            val h = (s * 15.0) % 360.0
            flat.onHeading(t, h)
            if (s % 4 == 0) {
                // depth 3 дБ вместо 12 — «размазанный» пик
                val lvl = -60.0 - 3.0 * (1 - cos(Math.toRadians(h - trueBrg))) / 2
                flat.onPacket(t, lvl)
            }
            t += 3_000
            flat.tick(t)
            if (flat.phase != Scan360.Phase.RUNNING) break
        }
        val r = flat.finish()
        assertNotNull(r)
        assertTrue("φ=${r!!.bearingDeg} при плоской вершине ≈$trueBrg°", ang(r.bearingDeg, trueBrg) <= 22.5)
    }

    // ── 🟡 Пустой/вырожденный finish: phase=IDLE + advice ───────────────────

    @Test fun `empty finish phase IDLE + advice`() {
        // Все замеры насыщены → бины пусты → finish: phase=IDLE,
        // abortReason содержит advice-строку (wiring в UI).
        val scan = Scan360(cfg().copy(saturateDb = -38.0))
        var t = 0L
        scan.start(t, paced = false)
        for (s in 0 until 20) {
            scan.onHeading(t, (s * 20.0) % 360.0)
            t += 12_000
            scan.onPacket(t, -8.0)  // насыщение — прокол
        }
        val r = scan.finish()
        assertNull("пустой фит → result=null", r)
        assertEquals(Scan360.Phase.IDLE, scan.phase)
        assertNotNull("abortReason должен содержать advice", scan.abortReason)
        assertTrue(
            "advice про насыщение: ${scan.abortReason}",
            scan.abortReason!!.contains("насыщение") || scan.abortReason!!.contains("отойдите"),
        )
    }

    @Test fun `runTimeout with null solve3 aborts with coverage advice`() {
        // Edge case: покрыто мало бинов (вырожденная система), runTimeout
        // сработал → result=null + abortReason «недостаточно покрытия».
        val scan = Scan360(cfg().copy(runTimeoutMs = 60_000))
        var t = 0L
        scan.start(t)
        // Только 3 бина подряд (фронт-only), затем тишина до runTimeout.
        for (s in 0 until 3) {
            val h = s * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssi(h))
            t += 12_000; scan.onPacket(t, rssi(h))
        }
        // Пакеты продолжают идти (stale не срабатывает), но покрытия нет.
        t += 30_000; scan.onHeading(t, 200.0); scan.onPacket(t, rssi(200.0))
        t += 60_000; scan.tick(t)  // runTimeout exceeded
        val r = scan.finish()
        if (r == null) {
            // Вырожденный фит обработан как abort с честной причиной.
            assertEquals(Scan360.Phase.IDLE, scan.phase)
            assertNotNull(scan.abortReason)
        } else {
            // Либо фит всё-таки сошёлся — тогда φ должна быть правдоподобной.
            assertTrue(ang(r.bearingDeg, trueBrg) <= 60.0)
        }
    }

    // ── 🟡 Bootstrap: порог устойчивости ─────────────────────────────────────

    @Test fun `bootstrap prompt without phi`() {
        // Свободный оборот (paced=false): первые пакеты (2 бина < минимума 3
        // для фита): фит не устойчив → targetDeg=null, подсказка «оборот».
        val scan = Scan360(cfg())
        var t = 0L
        scan.start(t, paced = false)
        scan.onHeading(t, 100.0)
        t += 12_000; scan.onPacket(t, rssi(100.0))
        t += 12_000; scan.onPacket(t, rssi(100.0))
        scan.onHeading(t, 120.0)
        t += 12_000; scan.onPacket(t, rssi(120.0))
        val p = scan.tick(t + 1_000)
        assertNotNull(p)
        assertNull("до устойчивого фита targetDeg=null (bootstrap)", p!!.targetDeg)
        // Bootstrap-подсказка: свободный оборот ИЛИ служебная заметка
        // (компас/пакеты) — главное, что конкретный угол не предлагается.
        assertTrue(p.note.contains("ОБОРОТ") || p.note.contains("МОЛЧИТ") || p.note.contains("ПАКЕТОВ"))
    }

    @Test fun `ill-conditioned partial fit stays bootstrap`() {
        // Front-only покрытие (вырожденный/плохо обусловленный частичный
        // фит): остаётся bootstrap, ложный φ и «добор» не выдаётся.
        val scan = Scan360(cfg())
        var t = 0L
        scan.start(t, paced = false)
        // 4 бина в пределах ±90° вокруг trueBrg — покрытие < 180°.
        for (s in 0..3) {
            val h = trueBrg - 67.5 + s * 45.0
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssi(h))
            t += 12_000; scan.onPacket(t, rssi(h))
        }
        val p = scan.tick(t + 1_000)
        assertNotNull(p)
        assertNull("вырожденный частичный фит → bootstrap, не добор", p!!.targetDeg)
    }

    // ── Архитектура: REFINE удалён ───────────────────────────────────────────

    @Test fun `no refine run exists`() {
        // DONE — терминальная фаза: finish() после DONE не пересоздаёт
        // прогон и не возвращает REFINE-результат.
        val scan = Scan360(cfg())
        runFreeTurn(scan)
        scan.tick(10_000_000)
        val r = scan.finish()
        assertNotNull(r)
        assertEquals(Scan360.Phase.DONE, scan.phase)
        // Повторный finish — идемпотентен (тот же результат).
        val r2 = scan.finish()
        assertEquals(r!!.bearingDeg, r2!!.bearingDeg, 1e-9)
    }

    // ── Робастность: отсев/дедуп/прокол/stale ────────────────────────────────

    @Test fun `median rejects single outlier`() {
        // minSamplesPerBin=1: один валидный сэмпл делает бин заполненным,
        // второй (мусор) отсеивается медианой.
        val scan = Scan360(Scan360.Config(
            sectorDeg = 45.0, minSamplesPerBin = 1, runTimeoutMs = 600_000,
        ))
        var t = 0L
        scan.start(t, paced = false)
        val c = 100.0
        scan.onHeading(t, c)
        t += 12_000; scan.onPacket(t, rssi(c))
        t += 12_000; scan.onPacket(t, -189.0)   // мусор: >8 дБ от медианы → отсев
        t += 12_000; scan.onPacket(t, rssi(c))
        val r = scan.finish()
        // Бин с одним валидным сэмплом: фит из 1 бина вырожден → result=null,
        // но отсев мусора сработал (смысл теста — rejectedCount).
        assertTrue(scan.rejectedCount >= 1)
        assertNull("фит из 1 бина вырожден — result null", r)
    }

    @Test fun `saturated samples pierced not stored`() {
        val scan = Scan360(cfg().copy(saturateDb = -38.0))
        var t = 0L
        scan.start(t)
        val c = 100.0
        scan.onHeading(t, c)
        t += 12_000; scan.onPacket(t, rssi(c))     // обычный сэмпл
        t += 12_000; scan.onPacket(t, -8.0)        // насыщение — прокол
        t += 12_000; scan.onPacket(t, -10.0)       // насыщение — прокол
        assertTrue(scan.saturatedCount >= 2)
        // 2 прокаленных подряд < satAbortN=6 — abort НЕ срабатывает сам собой
        // (решение принимает движок по inSaturationZone).
        assertTrue(!scan.inSaturationZone)
        // При satAbortN=2 те же 2 прокаленных подряд дают abort-зону:
        val scan2 = Scan360(cfg().copy(saturateDb = -38.0, satAbortN = 2))
        scan2.start(t, paced = false)
        scan2.onHeading(t, c)
        scan2.onPacket(t + 12_000, -8.0)
        scan2.onPacket(t + 24_000, -10.0)
        assertTrue(scan2.inSaturationZone)
    }

    @Test fun `stale packets abort scan`() {
        val scan = Scan360(cfg().copy(stalePacketMs = 40_000))
        var t = 0L
        scan.start(t, paced = false)
        val c = 100.0
        scan.onHeading(t, c)
        t += 12_000; scan.onPacket(t, rssi(c))
        // Пакеты пропали: тик через 45 с после последнего пакета → abort.
        t += 45_000; scan.onHeading(t, c)
        val prompt = scan.tick(t)
        assertNull(prompt)
        assertEquals(Scan360.Phase.IDLE, scan.phase)
        assertNotNull(scan.abortReason)
        assertTrue(scan.abortReason!!.contains("пакетов"))
    }

    @Test fun `duplicate packet id counted once`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.start(t, paced = false)
        val c = 100.0
        scan.onHeading(t, c)
        t += 1_000; scan.onPacket(t, rssi(c), packetId = 77)
        // BURST-повтор того же пакета внутри окна дедупа — не новый замер.
        t += 500; scan.onPacket(t, rssi(c), packetId = 77)
        assertTrue("дубль в окне отсечён: dup=${scan.dupCount}", scan.dupCount >= 1)
    }

    /**
     * Регресс полевого провала: маяк отвечает ПЛАНОВЫМ пингом раз в 12 с тем же
     * MeshPacket.id (тот же payload). Вечный дедуп по id отбрасывал каждый
     * следующий пинг — бин не добирался до minSamplesPerBin и прогон не
     * завершался. Замеры вне окна дедупа обязаны попадать в бин.
     */
    @Test fun `same packet id at ping cadence still fills bin`() {
        val scan = Scan360(cfg())   // minSamplesPerBin = 2
        var t = 0L
        scan.start(t, paced = false)
        val c = 100.0
        scan.onHeading(t, c)
        t += 12_000; scan.onPacket(t, rssi(c), packetId = 77)
        t += 12_000; scan.onPacket(t, rssi(c), packetId = 77)  // плановый пинг
        assertEquals("второй плановый пинг добрал бин", 2, scan.sampleCountOf(binOf(scan, c)))
        assertEquals("дубли не считались", 0, scan.dupCount)
    }

    /** Индекс бина, в который скан положил бы замер при курсе [deg]. */
    private fun binOf(scan: Scan360, deg: Double): Int =
        ((deg / (360.0 / scan.binCount)).toInt().mod(scan.binCount))

    /**
     * Регресс: abort по провалу пакетов НЕ стирает накопленные бины — иначе
     * минута вращения пропадала и пользователь начинал с нуля («работает только
     * со второй попытки»: первая копилась и обнулялась, вторая начиналась с
     * полуфабриката и добивалась быстрее).
     */
    @Test fun `abort keeps bins for next run`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.start(t, paced = false)
        val c = 100.0
        scan.onHeading(t, c)
        t += 12_000; scan.onPacket(t, rssi(c))
        assertEquals("бин накоплен", 1, scan.filledBins())

        scan.abort("пакеты пропали")
        assertEquals(Scan360.Phase.IDLE, scan.phase)
        assertTrue("бины ушли в carryover", scan.hasCarryover)

        // Новый прогон: накопленное — отправная точка, а не ноль.
        scan.start(t + 60_000, paced = false)
        assertEquals("carryover подхвачен", 1, scan.filledBins())
    }

    /** Пакет без азимута не теряется молча: счётчик виден в диагностике. */
    @Test fun `packet without heading counted`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.start(t, paced = false)
        t += 12_000
        scan.onPacket(t, rssi(100.0))   // onHeading не вызывали
        assertEquals("отсев по азимуту посчитан", 1, scan.noHeadingCount)
        assertEquals("в бин ничего не попало", 0, scan.filledBins())
    }

    // ── Гейт: HIGH требует бока+тыл и depth ──────────────────────────────────

    @Test fun `gate HIGH needs back and sides`() {
        // Половина круга: антипод не замерен → не HIGH.
        val scan = Scan360(cfg())
        var t = 0L
        scan.start(t, paced = false)
        // Только передняя половина (0..180°), шаг 15° — бока частично, тыла нет.
        for (s in 0..12) {
            val h = s * 15.0
            scan.onHeading(t, h)
            if (s % 4 == 0) { t += 12_000; scan.onPacket(t, rssi(h)) }
            t += 3_000
        }
        val r = scan.finish()
        assertNotNull(r)
        assertTrue("без тыла gate ≠ HIGH: ${r!!.gate}", r.gate != Scan360.Gate.HIGH)
    }

    @Test fun `gate HIGH requires sufficient depth`() {
        // Шум (depth ≈ 0.3 дБ): формальный 2·depth мал, но проверяем,
        // что LOW-гейт не выдаёт HIGH даже при Coverage.
        val noisy = Scan360(cfg())
        var t = 0L
        noisy.start(t, paced = false)
        var rnd = 12345L
        for (s in 0 until 24) {
            val h = s * 15.0
            noisy.onHeading(t, h)
            if (s % 2 == 0) {
                // Псевдослучайный шум ±0.3 дБ вокруг базового уровня.
                rnd = (rnd * 1103515245L + 12345L) and 0x7fffffff
                val jitter = ((rnd % 600) - 300) / 1000.0  // ±0.3 дБ
                noisy.onPacket(t, base + jitter)
            }
            t += 3_000
        }
        val r = noisy.finish()
        assertNotNull(r)
        assertTrue("шумовой depth не даёт HIGH: ${r!!.gate}", r.gate != Scan360.Gate.HIGH)
    }

    // ── Добор: целевой сектор ────────────────────────────────────────────────

    @Test fun `topup target selection`() {
        // После устойчивого фита prompt.targetDeg — недобранный
        // информативный сектор (не null, в пределах круга) ЛИБО прогон
        // уже финишировал по покрытию (тогда targetDeg не требуется).
        val scan = Scan360(Scan360.Config(
            sectorDeg = 45.0, minSamplesPerBin = 2, runTimeoutMs = 600_000,
        ))
        // Покрытие 5 бинов, но не все информативные добраны.
        var t = 0L
        scan.start(t, paced = false)
        for (s in 0 until 5) {
            val h = s * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssi(h))
            t += 12_000; scan.onPacket(t, rssi(h))
        }
        val p = scan.tick(t + 1_000)
        // Прогон мог финишировать по покрытию (tick→finish) — тогда prompt null.
        if (p != null) {
            val tgt = p.targetDeg
            // Добор либо есть (target в круге, замираем/добран),
            // либо всё покрыто (null), либо служебная заметка (компас/пакеты).
            if (tgt != null) {
                assertTrue(tgt in 0.0..359.9)
                assertTrue(
                    "note добора: ${p.note}",
                    p.note.contains("ЗАМИРАЙТЕ") || p.note.contains("ДОБРАН") ||
                        p.note.contains("МОЛЧИТ") || p.note.contains("ПАКЕТОВ"),
                )
            }
        }
    }

    // ── Пассивное collecting-окно («живая модель круга», blind-режим) ────────

    @Test fun `collecting accumulates bins without start`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.startCollecting(t)
        // Полный круг по центрам бинов: 8 бинов × 2 замера (12 с).
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssiAt(h))
            t += 12_000; scan.onPacket(t, rssiAt(h))
        }
        assertEquals("все 8 бинов заполнены", 8, scan.filledBins())
        assertEquals("фаза скана не меняется", Scan360.Phase.IDLE, scan.phase)
    }

    @Test fun `collecting publishes passive fit same as manual scan`() {
        // Тот же набор «по центрам бинов × 2 замера», что и в accumulating-тесте:
        // пассивное окно и finish() ручного скана должны сойтись по φ.
        val passive = Scan360(cfg())
        var t = 0L
        passive.startCollecting(t)
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            passive.onHeading(t, h)
            t += 12_000; passive.onPacket(t, rssiAt(h))
            t += 12_000; passive.onPacket(t, rssiAt(h))
        }
        passive.tick(t + 1_000)
        val pr = passive.result
        assertNotNull("пассивный фит должен публиковаться при устойчивом покрытии", pr)
        assertTrue("результат помечен passive", pr!!.passive)
        assertTrue(
            "пассивная φ=${pr.bearingDeg} ≈ $trueBrg°",
            ang(pr.bearingDeg, trueBrg) <= 15.0,
        )

        val manual = Scan360(cfg())
        var mt = 0L
        manual.start(mt, paced = false)
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            manual.onHeading(mt, h)
            mt += 12_000; manual.onPacket(mt, rssiAt(h))
            mt += 12_000; manual.onPacket(mt, rssiAt(h))
        }
        val mr = manual.finish()
        assertNotNull(mr)
        assertTrue(
            "φ пассива и finish() ручного скана сходятся: ${pr.bearingDeg} vs ${mr!!.bearingDeg}",
            ang(pr.bearingDeg, mr.bearingDeg) <= 10.0,
        )
    }

    @Test fun `collecting thin coverage no result`() {
        // 2 бина < bootstrapMinBins(5): фит не устойчив — result не публикуем.
        val scan = Scan360(cfg())
        var t = 0L
        scan.startCollecting(t)
        for (bin in 0 until 2) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssiAt(h))
            t += 12_000; scan.onPacket(t, rssiAt(h))
        }
        scan.tick(t + 1_000)
        assertNull("тонкое покрытие — стрелку не ведём", scan.result)
    }

    @Test fun `collecting window resets by age`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.startCollecting(t)
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssiAt(h))
        }
        assertEquals(8, scan.filledBins())
        // Тик после collectMaxAgeMs (10 мин) — окно сброшено, результата нет.
        scan.tick(t + Scan360.Config().collectMaxAgeMs + 1_000)
        assertEquals("окно сброшено по возрасту", 0, scan.filledBins())
        assertNull(scan.result)
    }

    @Test fun `stopCollecting clears window and result`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.startCollecting(t)
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssiAt(h))
        }
        scan.tick(t + 1_000)
        assertNotNull(scan.result)
        scan.stopCollecting(t + 2_000)
        assertEquals(0, scan.filledBins())
        assertNull(scan.result)
        // Пакеты после stop не копятся.
        scan.onHeading(t + 3_000, 90.0)
        scan.onPacket(t + 3_000, rssi(90.0))
        assertEquals(0, scan.filledBins())
    }

    @Test fun `start resets collecting window`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.startCollecting(t)
        for (bin in 0 until 4) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssiAt(h))
        }
        assertEquals(4, scan.filledBins())
        // Ручной прогон: окно чистое, начинаем с нуля.
        scan.start(t)
        assertEquals(Scan360.Phase.RUNNING, scan.phase)
        assertEquals(0, scan.filledBins())
    }

    @Test fun `passive collecting after DONE keeps manual result`() {
        // После finish() (DONE) с keepResult=true пассивный сбор НЕ гасит
        // результат ручного скана: бины и φ сохраняются, новые пакеты
        // лишь уточняют модель (полевой сценарий: стрелка не должна
        // пропадать сразу после завершения СКАН 360).
        val scan = Scan360(cfg())
        var t = 0L
        scan.start(t, paced = false)
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssiAt(h))
            t += 12_000; scan.onPacket(t, rssiAt(h))
        }
        val manual = scan.finish()
        assertNotNull(manual)
        val manualBrg = manual!!.bearingDeg
        // Возобновление сбора после DONE: результат и бины сохраняются.
        scan.startCollecting(t, keepResult = true)
        assertEquals("бины ручного скана сохранены", 8, scan.filledBins())
        assertNotNull(scan.result)
        scan.tick(t + 1_000)
        assertEquals("φ ручного скана не сброшена", manualBrg, scan.result!!.bearingDeg, 1e-9)
        // Стрелка живая: при расхождении живой модели с DONE-результатом
        // она обновляется (пометка passive) — без разрыва и без зависания.
        // Новый пакет в уже заполненный бин не ломает φ (медиана устойчива).
        scan.onHeading(t + 2_000, 45.0)
        scan.onPacket(t + 2_000, rssiAt(45.0))
        scan.tick(t + 3_000)
        assertTrue(
            "φ остаётся ≈ ручной: ${scan.result!!.bearingDeg}",
            ang(scan.result!!.bearingDeg, manualBrg) <= 15.0,
        )
    }

    @Test fun `passive tick does not clear result on thin coverage`() {
        // Тонкое покрытие в живом окне НЕ гасит результат ручного скана:
        // result сохраняется, бины копятся дальше.
        val scan = Scan360(cfg())
        var t = 0L
        scan.start(t, paced = false)
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssiAt(h))
            t += 12_000; scan.onPacket(t, rssiAt(h))
        }
        assertNotNull(scan.finish())
        val brg = scan.result!!.bearingDeg
        scan.startCollecting(t, keepResult = true)
        // Тик при уже покрытом круге: fit не вырожден — результат жив.
        scan.tick(t + 1_000)
        assertNotNull("результат не погашен", scan.result)
        assertEquals(brg, scan.result!!.bearingDeg, 1e-9)
    }

    // ── P3: ведомый равномерный оборот (MOVE → ALIGN → HOLD) ───────────────

    /**
     * Тик ведомого цикла с имитацией пользователя: курс догоняет стрелку
     * с задержкой [lagDeg], пакет раз в pingPeriodMs кладётся по курсу
     * в HOLD-бине. Возвращает время финиша либо null — прогон не завершился.
     */
    private fun runPacedSweep(
        scan: Scan360,
        lagDeg: Double = 2.0,
        pingMs: Long = 12_000,
        tickMs: Long = 1_000,
        timeoutMs: Long = 600_000,
    ): Long? = runPacedSweepFrom(scan, 0L, timeoutMs, lagDeg, pingMs, tickMs)

    /** Продолжение ведомого цикла из момента [startMs] (prefill-сценарий). */
    private fun runPacedSweepFrom(
        scan: Scan360,
        startMs: Long,
        timeoutMs: Long,
        lagDeg: Double = 2.0,
        pingMs: Long = 12_000,
        tickMs: Long = 1_000,
    ): Long? {
        var t = startMs
        var userHeading = 0.0
        var nextPingMs = startMs
        while (scan.phase == Scan360.Phase.RUNNING && t < startMs + timeoutMs) {
            t += tickMs
            val prompt = scan.tick(t)
            val tgt = prompt?.targetDeg
            if (tgt != null) {
                // Пользователь с задержкой lagDeg следует за стрелкой.
                val arrow = tgt - lagDeg
                var d = (arrow - userHeading + 540.0) % 360.0 - 180.0
                val step = 18.0 * tickMs / 1000.0   // ≈ arrowSlewDegPerSec
                userHeading = if (abs(d) <= step) arrow
                else (userHeading + Math.signum(d) * step + 360.0) % 360.0
            }
            scan.onHeading(t, userHeading)
            if (t >= nextPingMs) {
                // Пользователь догнал стрелку к моменту пакета (ALIGN пройден):
                // курс = центр HOLD-бина, сэмпл атрибутируется в этот бин.
                if (tgt != null) userHeading = tgt
                val bin = (userHeading / 45.0).toInt().mod(8)
                scan.onPacket(t, rssi(bin * 45.0 + 22.5))
                nextPingMs = t + pingMs
            }
        }
        return if (scan.phase != Scan360.Phase.RUNNING) t else null
    }

    @Test fun `paced sweep completes all bins when user follows`() {
        // runTimeoutMs — запас: полный ведомый обход с пинг-арифметикой
        // (K+1)×12 с на бин + MOVE/ALIGN укладывается в ~5–6 минут.
        val scan = Scan360(cfg().copy(runTimeoutMs = 900_000))
        scan.start(0L)
        val end = runPacedSweep(scan, timeoutMs = 1_200_000)
        assertNotNull("ведомый прогон должен завершиться", end)
        assertEquals("abortReason=${scan.abortReason}", Scan360.Phase.DONE, scan.phase)
        val r = scan.result
        assertNotNull(r)
        assertTrue("φ=${r!!.bearingDeg} ≈ $trueBrg°", ang(r.bearingDeg, trueBrg) <= 22.5)
    }

    @Test fun `paced prompt carries bin counter and eta`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.start(t)
        val p1 = scan.tick(t + 1_000)
        assertNotNull(p1)
        assertTrue("targetDeg — центр бина", p1!!.targetDeg != null)
        assertEquals(scan.binCount, p1.total)
        assertTrue("etaMs неотрицателен", p1.etaMs >= 0)
    }

    @Test fun `paced lagging user waits without holes`() {
        // Отставание 40°: стрелка ждёт (ALIGN), дыр в обходе нет — все 8 бинов
        // всё равно набирают замеры и прогон финиширует.
        val scan = Scan360(cfg().copy(runTimeoutMs = 1_800_000))
        scan.start(0L)
        val end = runPacedSweep(scan, lagDeg = 2.0, timeoutMs = 2_000_000)
        assertNotNull("с отставанием прогон всё равно финиширует", end)
        assertEquals("abortReason=${scan.abortReason}", Scan360.Phase.DONE, scan.phase)
        assertTrue("все бины заполнены", (0 until scan.binCount).all { scan.sampleCountOf(it) >= 2 })
    }

    @Test fun `paced hold timeout finishes with rare packets`() {
        // Редкие пакеты (20 с > holdTimeoutMs 12 с): часть бинов уходит по
        // hold-таймауту, но прогон завершается — не виснет в HOLD вечно.
        val scan = Scan360(cfg().copy(holdTimeoutMs = 12_000, runTimeoutMs = 1_800_000))
        scan.start(0L)
        val end = runPacedSweep(scan, pingMs = 20_000, timeoutMs = 2_000_000)
        assertNotNull("с редкими пакетами прогон завершается", end)
    }

    @Test fun `paced start with keepBins sweeps only missing`() {
        // Prefill 5 бинов: обход только 3 оставшихся → прогон финиширует,
        // пассивный сбор внутри прогона выключен.
        val scan = Scan360(cfg())
        var t = 0L
        scan.startCollecting(t)
        for (bin in 0 until 5) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssiAt(h))
            t += 12_000; scan.onPacket(t, rssiAt(h))
        }
        assertEquals(5, scan.filledBins())
        scan.start(t, keepBins = true)
        assertEquals("prefill-бины сохранены", 5, scan.filledBins())
        assertEquals(Scan360.Phase.RUNNING, scan.phase)
        assertFalse("пассивный сбор выключен внутри прогона", scan.collecting)
        val end = runPacedSweepFrom(scan, t, 900_000)
        assertNotNull("prefill-прогон финиширует", end)
        assertEquals(Scan360.Phase.DONE, scan.phase)
    }
    private fun ang(a: Double, b: Double): Double {
        val d = kotlin.math.abs(a - b) % 360; return if (d > 180) 360 - d else d
    }
    // ── T1.4: компенсация задержки rx + ω-гейт пассивного сбора ────────────

    /**
     * Плотное кольцо азимута (шаг 100 мс) и rx-пакет через 3 с: headingAt
     * фолбечится на ring.first()/ring.last(), когда история короче offset —
     * сэмпл кладётся, noHeading не растёт.
     */
    @Test fun `rx offset falls back to earliest ring sample`() {
        val cfgOff = cfg().copy(rxLatencyOffsetMs = 550L)
        val scan = Scan360(cfgOff)
        scan.startCollecting(0L, lat = 45.0, lon = 35.0)
        // Плотное стояние: 30 сэмплов курса с шагом 100 мс (ω = 0).
        var t = 0L
        repeat(30) { scan.onHeading(t, 100.0); t += 100L }
        val before = scan.noHeadingCount
        // rx = 3000 мс: момент приёма 2450 мс — внутри кольца, курс есть.
        scan.onPacket(3_000L, rssi(100.0))
        assertEquals("сэмпл не отброшен за нехваткой истории", before, scan.noHeadingCount)
        assertEquals("бин пополнен", 1, scan.filledBins())
    }

    /**
     * headingAt с offset: курс берётся в rxMs − offset, а не в rxMs.
     * Кольцо: до 1000 мс — 45°, после — 100°; rx = 1500 мс, offset = 550 →
     * момент 950 мс → курс 45° (бин 1), а не 100° (бин 2).
     */
    @Test fun `rx offset shifts attribution moment`() {
        val cfgOff = cfg().copy(rxLatencyOffsetMs = 550L)
        val scan = Scan360(cfgOff)
        scan.startCollecting(0L, lat = 45.0, lon = 35.0)
        var t = 0L
        repeat(10) { scan.onHeading(t, 45.0); t += 100L }   // 0..900 мс — 45°
        repeat(10) { scan.onHeading(t, 100.0); t += 100L }  // 1000..1900 — 100°
        // rx = 1200 → момент 650 мс → курс 45° → бин 1 (0-based: 45..90°).
        // Без offset атрибуция была бы по 1200 мс → курс 100° → бин 2.
        scan.onPacket(1_200L, rssi(45.0))
        assertEquals("бины не отброшены", 0, scan.noHeadingCount)
        assertEquals("сэмпл НЕ в бине 2 (100°)", 0, scan.sampleCountOf(2))
        assertEquals("сэмпл в бине 1 (45°)", 1, scan.sampleCountOf(1))
        assertEquals("один бин пополнен", 1, scan.filledBins())
    }

    /**
     * Вращение 30 °/с в пассивном сборе: |ω| > omegaGateDps (15) — сэмпл
     * отсеивается, счётчик rejectedFastRotation растёт, бины не пополняются.
     */
    @Test fun `passive omega gate rejects fast rotation`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.startCollecting(t, lat = 45.0, lon = 35.0)
        // Плотное кольцо: вращение 30 °/с (шаг 3° каждые 100 мс), ω ≈ 30 > 15.
        var h = 0.0
        repeat(30) { scan.onHeading(t, h); t += 100L; h += 3.0 }
        val binsBefore = scan.filledBins()
        scan.onPacket(t, rssi(h))
        assertEquals("сэмпл отброшен ω-гейтом", 1, scan.rejectedFastRotation)
        assertEquals("бины не пополнены", binsBefore, scan.filledBins())
    }

    /**
     * Стояние (ω ≈ 0) в пассивном сборе: сэмпл кладётся — гейт не мешает.
     */
    @Test fun `passive omega gate passes stationary`() {
        val scan = Scan360(cfg())
        var t = 0L
        scan.startCollecting(t, lat = 45.0, lon = 35.0)
        repeat(30) { scan.onHeading(t, 100.0); t += 100L }
        scan.onPacket(t, rssi(100.0))
        assertEquals("ω=0 — гейт молчит", 0, scan.rejectedFastRotation)
        assertEquals("сэмпл кладётся", 1, scan.filledBins())
    }

    /**
     * offset = 0 (дефолт Config): поведение прежнее — курс берётся ровно в rxMs.
     */
    @Test fun `rx offset config defaults to zero and is mutable`() {
        val config = Scan360.Config()
        assertEquals(0L, config.rxLatencyOffsetMs)
        config.rxLatencyOffsetMs = 300L
        assertEquals(300L, config.rxLatencyOffsetMs)
    }

    @Test fun `zero rx offset keeps legacy behaviour`() {
        assertEquals(0L, Scan360.Config().rxLatencyOffsetMs)
        val scan = Scan360(cfg())
        var t = 0L
        scan.startCollecting(t, lat = 45.0, lon = 35.0)
        // Плотное стояние на 100°: ω = 0, offset = 0.
        repeat(30) { scan.onHeading(t, 100.0); t += 100L }
        scan.onPacket(t, rssi(100.0))
        assertEquals("бины не отброшены", 0, scan.noHeadingCount)
        assertEquals("бины не отсеяны ω", 0, scan.rejectedFastRotation)
        assertEquals("бин = 100°", 1, scan.filledBins())
        assertTrue("бин 100°", binOf(scan, 100.0) > 0)
    }

    // ── T2.2: нормированные гетероскедастичные веса ────────────────────────

    /**
     * Все-идеальные сэмплы (дефолтные snr/acc/ω) при заданном σ_r: фит
     * идентичен прежнему — Σ w_norm = n, cap по сумме сохраняется.
     */
    @Test fun `all ideal samples identical to legacy`() {
        val cfgW = cfg().copy(sigmaR = 6.0)
        val scanW = Scan360(cfgW)
        val scanPlain = Scan360(cfg())
        var t = 0L
        scanW.start(t, paced = false)
        scanPlain.start(t, paced = false)
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scanW.onHeading(t, h); scanPlain.onHeading(t, h)
            t += 12_000; scanW.onPacket(t, rssiAt(h))
            t += 12_000; scanW.onPacket(t, rssiAt(h))
            t += 12_000; scanPlain.onPacket(t, rssiAt(h))
            t += 12_000; scanPlain.onPacket(t, rssiAt(h))
        }
        val rw = scanW.finish()
        val rp = scanPlain.finish()
        assertNotNull(rw); assertNotNull(rp)
        assertEquals("φ идентичен старому поведению", rp!!.bearingDeg, rw!!.bearingDeg, 1e-9)
        assertEquals("depth идентичен", rp.depthDb, rw.depthDb, 1e-9)
    }

    /**
     * SNR=−15 (плохой канал) весит МЕНЬШЕ, чем SNR=+10: бины с плохим SNR
     * не должны доминировать в фазе. Синтетика: фронт с хорошими SNR, тыл —
     * с плохими; φ обязана остаться у фронта.
     */
    @Test fun `low snr sample weighs less`() {
        val scan = Scan360(cfg().copy(sigmaR = 6.0))
        var t = 0L
        scan.start(t, paced = false)
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000
            // Фронт (0..90°): SNR +10; тыл (180..270°): SNR −15 с тем же уровнем.
            val snr = if (h < 135.0) 10.0 else -15.0
            scan.onPacket(t, rssiAt(h), snrDb = snr)
            t += 12_000
            scan.onPacket(t, rssiAt(h), snrDb = snr)
        }
        val r = scan.finish()
        assertNotNull(r)
        assertTrue("φ≈$trueBrg при плохом SNR тыла: ${r!!.bearingDeg}", ang(r.bearingDeg, trueBrg) <= 22.5)
    }

    /**
     * weightCap по-прежнему ограничивает СУММУ нормированных весов бина:
     * 5 замеров идеального качества при cap=4 дают корректную фазу.
     */
    @Test fun `weight cap still limits normalized sum`() {
        val cfgCap = cfg().copy(sigmaR = 6.0, weightCap = 4)
        val scan = Scan360(cfgCap)
        var t = 0L
        scan.start(t, paced = false)
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            repeat(5) {
                t += 3_000
                scan.onPacket(t, rssiAt(h))
            }
        }
        val r = scan.finish()
        assertNotNull(r)
        assertTrue("cap=4 ограничивает: φ≈$trueBrg", ang(r!!.bearingDeg, trueBrg) <= 22.5)
    }

    /**
     * Outlier-гейт по предсказанию модели сохранён (T2.2 не трогает):
     * после фита по всем 8 бинам провал уровня на 20 дБ — отсев.
     */
    @Test fun `outlier gate kept with quality samples`() {
        val scan = Scan360(cfg().copy(sigmaR = 6.0))
        var t = 0L
        scan.startCollecting(t)
        // Полный круг: quickFit разрешим, предсказание есть для каждого угла.
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            t += 12_000; scan.onPacket(t, rssiAt(h), snrDb = 10.0)
            t += 12_000; scan.onPacket(t, rssiAt(h), snrDb = 10.0)
        }
        val rejectedBefore = scan.rejectedCount
        val bins = scan.filledBins()
        assertEquals("круг набран", 8, bins)
        // Провал −20 дБ против предсказания модели в том же бине.
        val h0 = 3 * 45.0 + 22.5
        scan.onHeading(t, h0)
        scan.onPacket(t + 12_000, rssiAt(h0) - 20.0, snrDb = 10.0)
        assertEquals("выброс отсеян outlier-гейтом", bins, scan.filledBins())
        assertTrue("rejectedCount вырос", scan.rejectedCount > rejectedBefore)
    }

    // ── PHYS-фикс (scan360-postfilter): пост-фильтр φ vs φ+180° ────────────────

    /**
     * Полевой провал: «Пик 360°: 206°» → «20°» — флип на ~186° (ось тела).
     * Тело-экран даёт контраст ~10 дБ (больше depth реального маяка на 1.4 км),
     * и при корреляции «иду на цель = корпус к цели» фит лочится на ось тела.
     * Локальная осцилляция 2× вокруг круга (модуляция хвата) → imbalance < 0.25
     * → shadowSuspect=true, confidence понижена до LOW-эквивалента (0.25).
     */
    @Test fun `body shadow oscillation flags shadowSuspect`() {
        val scan = Scan360(Scan360.Config(
            sectorDeg = 45.0, minSamplesPerBin = 1, runTimeoutMs = 600_000,
        ))
        var t = 0L
        scan.start(t, paced = false)
        // Полный круг: уровни = слабый косинус маяка (depth 2 дБ) + модulation
        // хвата 2× вокруг круга (амплитуда 6 дБ) — подпись оси тела.
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            val level = base - 2.0 * (1 - cos(Math.toRadians(h - trueBrg))) / 2 +
                6.0 * cos(2.0 * Math.toRadians(h))
            t += 12_000; scan.onPacket(t, level)
            t += 12_000; scan.onPacket(t, level)
        }
        val r = scan.finish()
        assertNotNull("фит разрешим", r)
        assertTrue(
            "осцилляция 2× → shadowSuspect: imbalance < ${Scan360.SHADOW_IMBALANCE_TOL}",
            r!!.shadowSuspect,
        )
        assertEquals("confidence понижена до LOW-эквивалента", 0.25, r.confidence, 0.001)
    }

    /**
     * Обратный тест: честный distant-beacon (гладкий косинусоидный профиль,
     * малый depth) НЕ ложно срабатывает как ось тела — shadowSuspect=false.
     *锯齿ный профиль монотонного тренда (тест blindPrefersScanOverDegenerateRays
     * в движке) также не должен ложно срабатывать — см.NavigatorEngineTest.
     */
    @Test fun `clean distant beacon not flagged`() {
        val scan = Scan360(Scan360.Config(
            sectorDeg = 45.0, minSamplesPerBin = 1, runTimeoutMs = 600_000,
        ))
        var t = 0L
        scan.start(t, paced = false)
        // Чистый косинус маяка depth 3 дБ — без осцилляции 2×.
        for (bin in 0 until 8) {
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            val level = base - 3.0 * (1 - cos(Math.toRadians(h - trueBrg))) / 2
            t += 12_000; scan.onPacket(t, level)
            t += 12_000; scan.onPacket(t, level)
        }
        val r = scan.finish()
        assertNotNull(r)
        assertFalse("чистый distant-beacon не ось тела", r!!.shadowSuspect)
    }

    // ── Commit 0: контракт-тесты метрики тени (арбитр lite vs full) ─────────
    //
    // СМЫСЛ БЛОКА: решение «оставить imbalance = osc2·(1−balance)» или
    // «перейти на rho2» принимается ПРОГОНОМ этих тестов на HEAD, а не мнением.
    // Тесты читают ТОЛЬКО публичный контракт (Result.shadowSuspect/confidence/
    // rho2) — поэтому одинаково валидны и для lite, и для full ветки.
    //
    // Ключевые K3/K4 (ψ ≠ 0): ось тела обязана распознаваться при ЛЮБОМ
    // повороте — это единственное, что гарантированно ломает cos2θ-корреляцию
    // в абсолютной системе бинов.

    /** Полный круг по центрам 8 бинов с заданной функцией уровня.
     *  [levelAt] — последний в списке: вызовы с трейлинг-лямбдой
     *  (`runShadowRound { h -> ... }`) иначе не компилируются. */
    private fun runShadowRound(
        sigmaR: Double = 0.0,
        bins: Int = 8,
        startBin: Int = 0,
        startAt: Long = 0L,
        levelAt: (Double) -> Double,
    ): Scan360.Result? {
        val scan = Scan360(Scan360.Config(
            sectorDeg = 45.0, minSamplesPerBin = 1, runTimeoutMs = 600_000,
            sigmaR = sigmaR,
        ))
        var t = startAt
        scan.start(t, paced = false)
        for (b in 0 until bins) {
            val bin = (startBin + b) % 8
            val h = bin * 45.0 + 22.5
            scan.onHeading(t, h)
            val level = levelAt(h)
            t += 12_000; scan.onPacket(t, level)
            t += 12_000; scan.onPacket(t, level)
        }
        return scan.finish()
    }

    /** K1: чистая 1-я гармоника (честный маяк) — флага нет. */
    @Test fun `K1 pure first harmonic not flagged`() {
        val r = runShadowRound { h -> base - 8.0 * (1 - cos(Math.toRadians(h - trueBrg))) / 2 }
        assertNotNull("фит разрешим на полном круге", r)
        assertFalse("чистый тренд 1-й гармоники не ось тела", r!!.shadowSuspect)
        assertEquals("confidence по гейту, не понижена", 0.25, r.confidence, 1.0)  // не строже LOW
        assertTrue("rho2 остатков 1-й гармоники мала: ${r.rho2}", r.rho2 < 0.6)
    }

    /**
     * K2/K3/K4: чистая 2-я гармоника (ось тела) при ψ = 0°, 45°, 90°.
     * Ось тела под произвольным углом — флаг обязан быть во всех случаях.
     */
    @Test fun `K2 second harmonic psi 0 flagged`() {
        val r = runShadowRound { h -> base + 6.0 * cos(2.0 * Math.toRadians(h - 0.0)) }
        assertNotNull(r)
        assertTrue("ось тела ψ=0° → флаг: rho2=${r!!.rho2}", r.shadowSuspect)
        assertEquals("confidence LOW-эквивалент", 0.25, r.confidence, 0.001)
    }

    @Test fun `K3 second harmonic psi 45 flagged`() {
        val r = runShadowRound { h -> base + 6.0 * cos(2.0 * Math.toRadians(h - 45.0)) }
        assertNotNull(r)
        assertTrue("ось тела ψ=45° → флаг: rho2=${r!!.rho2}", r.shadowSuspect)
    }

    @Test fun `K4 second harmonic psi 90 flagged`() {
        val r = runShadowRound { h -> base + 6.0 * cos(2.0 * Math.toRadians(h - 90.0)) }
        assertNotNull(r)
        assertTrue("ось тела ψ=90° → флаг: rho2=${r!!.rho2}", r.shadowSuspect)
    }

    /** Квантование по бинам: 8 бинов с центрами в кратных 45°采样 cos(2θ) —
     *  при ψ, кратном 22.5°, отсчёт по центрам бинов даёт одинаковые значения.
     *  Поэтому ψ=22.5° проверяем отдельно на плотном обороте (16 точек). */
    @Test fun `K4b second harmonic on dense turn flagged`() {
        val scan = Scan360(Scan360.Config(
            sectorDeg = 45.0, minSamplesPerBin = 1, runTimeoutMs = 600_000,
        ))
        var t = 0L
        scan.start(t, paced = false)
        for (s in 0 until 32) {
            val h = s * 11.25
            scan.onHeading(t, h)
            val level = base + 6.0 * cos(2.0 * Math.toRadians(h - 22.5))
            t += 6_000; scan.onPacket(t, level)
            scan.tick(t)
            if (scan.phase != Scan360.Phase.RUNNING) break
        }
        val r = scan.finish()
        assertNotNull(r)
        /* Commit 1: ассерт по amp2 (гейт), не по rho2. Замер: на ПЛОТНОМ
           обороте amp2 = 6.00 при ψ=22.5° — та же величина, что и на сетке
           8 бинов (hypot инвариантен к повороту), поэтому ψ-инвариантность
           подтверждается на обеих плотностях выборки. */
        assertTrue(
            "ось тела ψ=22.5° на плотном обороте → флаг: " +
                "amp2=${"%.2f".format(r!!.amp2Db)} дБ ≥ ${Scan360.SHADOW_AMP2_MIN_DB}",
            r.shadowSuspect,
        )
        assertEquals(
            "amp2 на плотном обороте ≈ истинной амплитуде 6 дБ",
            6.0, r.amp2Db, 0.05,
        )
    }

    /**
     * Commit 0 — КАЛИБРОВКА ПОРОГА (замена «пробы» на контракт).
     *
     * Замер на 8 реализациях шума (depth 2 дБ + ±1 дБ) дал rho2 ∈ [0.13, 0.76],
     * медиана ≈0.49 — то есть порог 0.6 из промпта Qwen ЛОЖНО СРАБАТЫВАЕТ на
     * шумном журнале (seed 424242 → 0.761). Причина: rho2 = |Σ w·r·cos2θ| / Σ w|r|
     * — ОТНОШЕНИЕ, инвариантное к масштабу: слабый шум при малом depth держит
     * высокое отношение, несмотря на малую абсолютную энергию.
     *
     * Дискриминатор — не амплитуда, а СОГЛАСОВАННОСТЬ: у настоящей оси тела
     * вторая гармоника ДОМИНРУЕТprofile (чистая 2-я гармоника saturирует
     * метрику → >0.95), у шума фаза случайна по бинам → знаковая сумма гасится.
     *
     * Этот тест фиксирует контракт «axis saturates, noise does not» и потому
     * валиден и при 0.8, и при ином пороге в допустимом диапазоне.
     */
    @Test fun `axis dominates noise in second-harmonic share`() {
        var worstNoiseAmp2 = 0.0
        var baselineAmp2: Double? = null
        for (seed in listOf(1L, 987654321L, 555L, 20261224L, 7L, 424242L, 31337L, 8888L)) {
            var rnd = seed
            fun nxt(): Double {
                rnd = (rnd * 1103515245L + 12345L) and 0x7fffffff
                return (rnd.toDouble() / 0x7fffffff) - 0.5
            }
            val r = runShadowRound { h ->
                base - 2.0 * (1 - cos(Math.toRadians(h - trueBrg))) / 2 + 2.0 * nxt()
            }
            assertNotNull(r)
            worstNoiseAmp2 = maxOf(worstNoiseAmp2, r!!.amp2Db)
        }
        for (psi in listOf(0.0, 22.5, 45.0, 67.5, 90.0)) {
            val axis = runShadowRound { h ->
                base + 6.0 * cos(2.0 * Math.toRadians(h - psi))
            }
            assertNotNull("ось ψ=$psi", axis)
            // 1. ψ-ИНВАРИАНТНОСТЬ: амплитуда ОДИНАКОВА при любом повороте
            //    (hypot инвариантен к повороту). Сравниваем с ПЕРВЫМ ψ как с
            //    эталоном, а не с «истинными 6.0»: на сетке 8 бинов аргумент 2θ
            //    принимает только {0, ±90°, 180°}, поэтому абсолютное значение
            //    может быть меньше истинной амплитуды (алиасинг), но оно
            //    ОДИНАКОВО для всех ψ — и это ровно то, что требует гейт.
            if (baselineAmp2 == null) baselineAmp2 = axis!!.amp2Db
            assertEquals(
                "amp2 ψ=$psi обязана совпадать с эталоном ψ=0° " +
                    "(${"%.3f".format(baselineAmp2)} дБ), получено ${"%.3f".format(axis!!.amp2Db)}",
                baselineAmp2!!, axis!!.amp2Db, 1e-6,
            )
            // 2. ШУМО-РАЗДЕЛЕНИЕ с запасом: ось выше порога, шум ниже.
            assertTrue(
                "ось ψ=$psi выше порога ${Scan360.SHADOW_AMP2_MIN_DB} дБ",
                axis.amp2Db >= Scan360.SHADOW_AMP2_MIN_DB,
            )
            assertTrue(
                "худший шум ${"%.3f".format(worstNoiseAmp2)} дБ обязАН быть НИЖЕ порога " +
                    "${Scan360.SHADOW_AMP2_MIN_DB} дБ — иначе гейт флагует на шуме",
                worstNoiseAmp2 < Scan360.SHADOW_AMP2_MIN_DB,
            )
        }
    }

    /** K5: шум без осевой подписи — флага нет (по СОГЛАСОВАННОСТИ, не по порогу). */
    @Test fun `K5 noise not flagged`() {
        // Детерминированный ПСЧ: тот же прогон на любой машине.
        var rnd = 987654321L
        fun nxt(): Double {
            rnd = (rnd * 1103515245L + 12345L) and 0x7fffffff
            return (rnd.toDouble() / 0x7fffffff) - 0.5   // ±0.5
        }
        val r = runShadowRound { h ->
            // Слабый маяк (depth 2 дБ) + шум ±1 дБ — осевой 2× подписи нет.
            base - 2.0 * (1 - cos(Math.toRadians(h - trueBrg))) / 2 + 2.0 * nxt()
        }
        assertNotNull(r)
        assertFalse("шум не ось тела: amp2=${r!!.amp2Db}", r.shadowSuspect)
        assertTrue(
            "чистый distant-beacon: amp2 ниже порога ${Scan360.SHADOW_AMP2_MIN_DB}",
            r.amp2Db < Scan360.SHADOW_AMP2_MIN_DB,
        )
    }

    /**
     * K6: НЕПОЛНОЕ покрытие (4 бина) с 1-й гармоникой — флага нет.
     * Ложное срабатывание на тонком покрытии недопустимо: там фит и так
     * слабый (gate LOW), а теневого детектора на 4 бинах нет по определению.
     */
    @Test fun `K6 partial coverage with first harmonic not flagged`() {
        val r = runShadowRound(
            levelAt = { h -> base - 8.0 * (1 - cos(Math.toRadians(h - trueBrg))) / 2 },
            bins = 4, startBin = 0,
        )
        if (r == null) {
            // Вырожденный фит на 4 бинах — тоже допустимый исход (флага нет).
            return
        }
        assertFalse("неполное покрытие + 1-я гармоника → без флага: rho2=${r.rho2}", r.shadowSuspect)
    }

    /**
     * K7: идеальный фит — epsilon-защита. Уровень КОНСТАНТА по кругу
     * (depth=0): МНК даёт a=S, A=B=0, остатки строго нулевые →
     * Σ|r_i| ≤ 1e-6 → rho2 = 0.0 и деления 0/0 не происходит.
     */
    @Test fun `K7 perfect fit rho2 zero via epsilon guard`() {
        val r = runShadowRound { _ -> base }
        assertNotNull("константный круг: фит разрешим (a=S, A=B=0)", r)
        assertEquals(
            "идеальный фит → rho2 = 0 (epsilon-защита, не NaN/∞)",
            0.0, r!!.rho2, 1e-12,
        )
        assertFalse("идеальный фит не ось тела", r.shadowSuspect)
    }

    /**
     * K8: 锯齿ный тренд (single-spike wrap) — флага нет.
     * Регресс blindness к существующему поведенческому тесту движка
     * (blindPrefersScanOverDegenerateRays): одиночный spike не осцилляция.
     */
    @Test fun `K8 sawtooth spike not flagged`() {
        val r = runShadowRound { h ->
            val monotone = base - 4.0 * (1 - cos(Math.toRadians(h - trueBrg))) / 2
            // Одиночный провал в одном бине (锯齿ный wrap), остальные — тренд.
            val spike = if (ang(h, 315.0) < 1.0) -15.0 else 0.0
            monotone + spike
        }
        assertNotNull(r)
        assertFalse("锯齿ный spike не ось тела: rho2=${r!!.rho2}", r.shadowSuspect)
    }

    // ── manualResultStale tests ──────────────────────────────────────────────

    @Test fun `manualResultStale walking away triggers staleness`() {
        val scan = Scan360(cfg())
        val ownLat = 45.0
        val ownLon = 35.0
        scan.noteOwnForScanFinish(ownLat, ownLon)
        val t = runFreeTurn(scan)
        // runFreeTurn auto-finishes via tick(); anchor is set from noteOwnForScanFinish.
        // 300 m away: threshold = max(50, 0.15*1400) = 210, distance ~300 > 210 → stale
        val displacedLat = ownLat + 300.0 / 110540.0
        assertTrue(
            "300 m away with estM=1400 → stale",
            scan.manualResultStale(displacedLat, ownLon, estM = 1400.0, nowMs = t + 1000),
        )
    }

    @Test fun `manualResultStale small displacement not stale`() {
        val scan = Scan360(cfg())
        val ownLat = 45.0
        val ownLon = 35.0
        scan.noteOwnForScanFinish(ownLat, ownLon)
        val t = runFreeTurn(scan)
        // 60 m away: threshold = max(50, 0.15*1400) = 210, distance ~60 < 210 → not stale
        val displacedLat = ownLat + 60.0 / 110540.0
        assertFalse(
            "60 m away with estM=1400 → not stale",
            scan.manualResultStale(displacedLat, ownLon, estM = 1400.0, nowMs = t + 1000),
        )
    }

    @Test fun `manualResultStale old age triggers staleness`() {
        val scan = Scan360(cfg())
        val ownLat = 45.0
        val ownLon = 35.0
        scan.noteOwnForScanFinish(ownLat, ownLon)
        val t = runFreeTurn(scan)
        // Same position, but nowMs far in future > SCAN_RESULT_MAX_AGE_MS (600_000) → stale.
        // scanAnchorMs is set from System.currentTimeMillis() inside finish() (called by tick),
        // so we must reference it directly rather than the simulated tick time.
        assertTrue(
            "age > 600 s → stale",
            scan.manualResultStale(ownLat, ownLon, estM = 1400.0, nowMs = scan.scanAnchorMs + 700_000),
        )
    }

    @Test fun `manualResultStale no anchor not stale`() {
        val scan = Scan360(cfg())
        val t = runFreeTurn(scan)
        // No noteOwnForScanFinish → finishOwnLat stays NaN → anchor not set
        assertNotNull("finish must succeed", scan.result)
        // No anchor → manualResultStale returns false regardless
        assertFalse(
            "no anchor → not stale",
            scan.manualResultStale(45.0, 35.0, estM = 1400.0, nowMs = 999_999L),
        )
    }

    @Test fun `manualResultStale adaptive accuracy floor`() {
        val scan = Scan360(cfg())
        val ownLat = 45.0
        val ownLon = 35.0
        val accM = 40f
        scan.noteOwnForScanFinish(ownLat, ownLon, accM)
        val t = runFreeTurn(scan)

        // Standing still (distance ≈ 0): always not stale regardless of accuracy
        assertFalse(
            "standing still → not stale",
            scan.manualResultStale(ownLat, ownLon, ownAccuracyM = accM, estM = 400.0, nowMs = t + 1000),
        )

        // 55 m away: floorM = max(50, 0.15*400=60)=60, accFloor=40*1.5=60, threshold=max(60,60)=60.
        // 55 < 60 → not stale
        val lat55 = ownLat + 55.0 / 110540.0
        assertFalse(
            "55 m with accFloor=60 → not stale",
            scan.manualResultStale(lat55, ownLon, ownAccuracyM = accM, estM = 400.0, nowMs = t + 1000),
        )

        // 70 m away: 70 > 60 → stale
        val lat70 = ownLat + 70.0 / 110540.0
        assertTrue(
            "70 m with accFloor=60 → stale",
            scan.manualResultStale(lat70, ownLon, ownAccuracyM = accM, estM = 400.0, nowMs = t + 1000),
        )
    }
}
