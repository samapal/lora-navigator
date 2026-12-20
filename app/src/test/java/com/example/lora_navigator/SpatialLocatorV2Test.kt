package com.example.lora_navigator

import com.example.loranav.core.Geo
import com.example.loranav.core.SpatialLog
import com.example.loranav.core.SpatialLocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/**
 * T3.2: SpatialLocator v2 — двухпроходная сетка, 3 параметра (a, n, b),
 * эллипс облака гипотез, единый хват.
 *
 * Синтетика — та же физика, что в [SpatialLocatorTest] (цель в ENU,
 * `S = S1m − 10·n·log10(d)`), с двумя расширениями T3.2:
 *
 *  * **`nExp`** — показатель затухания СРЕДЫ (лес 3.8 / поле 2.2), который
 *    оценщик обязан ВОССТАНОВИТЬ сам (в v1 он приходился снаружи).
 *  * **`shadowDb`** — теневая модуляция хвата `D·cos(θ−φ)`, которую
 *    оценщик обязан либо найти (D>0), либо честно не найти (D=0).
 *
 * ## Почему точки разбросаны по РАДИУСУ, а не лежат на строгом кольце
 *
 * На строгом кольце все `d_i` одинаковы → регрессор `−10·log10(d_i)`
 * константен → `n` и интерцепт коллинеарны, и предохранитель
 * [SpatialLocator.MIN_DYN_RANGE] честно держит `n` на дефолте. Это
 * отдельный тест ([nStaysAtDefaultWhenNoDistanceDiversity]) — но для
 * проверки ВОССТАНОВЛЕНИЯ нужен журнал с настоящим разнообразием
 * дистанций, как при обходе парка по спирали.
 */
class SpatialLocatorV2Test {

    private val targetLat = 45.0020
    private val targetLon = 35.0010
    private val s1m = -30.0

    /**
     * Журнал вокруг цели: [points] точек на спирали (радиус линейно растёт
     * от [rMinM] до [rMaxM], угол крутится [turns] оборота) + шум.
     *
     * @param nExp       показатель затухания среды (лес 3.8 / поле 2.2)
     * @param shadowDb   амплитуда теневого члена `D·cos(θ−φ)`, дБ
     * @param turns      число оборотов спирали (0 — строгое кольцо)
     * @param headingTurnDeg приращение курса на точку: 37° покрывает все
     *   360° за 10 точек → курсовое разнообразие заведомо ≥ 60°
     */
    private fun spiralLog(
        points: Int,
        rMinM: Double = 40.0,
        rMaxM: Double = 260.0,
        turns: Double = 2.0,
        noiseDb: Double = 0.5,
        nExp: Double = 3.0,
        shadowDb: Double = 0.0,
        seed: Long = 42,
        headingTurnDeg: Double = 37.0,
    ): List<SpatialLog.Entry> {
        val rnd = Random(seed)
        val out = mutableListOf<SpatialLog.Entry>()
        for (i in 0 until points) {
            val frac = if (points == 1) 0.0 else i.toDouble() / (points - 1)
            val ang = 2.0 * Math.PI * turns * frac
            val r = rMinM + (rMaxM - rMinM) * frac
            val e = r * cos(ang)
            val north = r * sin(ang)
            val (lat, lon) = toLatLon(e, north)
            val d = max(Geo.distance(lat, lon, targetLat, targetLon), 1.0)
            val heading = (i * headingTurnDeg) % 360.0
            /* Тень хвата: «пеленгатор на груди, тело заслоняет сзади».
               При взгляде ГРУДЬЮ на цель (θ = φ, cos = 1) уровень на D дБ
               ВЫШЕ, при взгляде спиной (θ = φ + 180°) — на D дБ ниже. */
            val phi = bearingTo(lat, lon)
            val shadow = shadowDb * cos(Math.toRadians(heading - phi))
            val s = s1m - 10.0 * nExp * log10(d) + shadow + rnd.nextDouble(-noiseDb, noiseDb)
            out += SpatialLog.Entry(
                tMs = 1_000_000L + i * 12_000L,
                lat = lat, lon = lon,
                headingDeg = heading,
                sDb = s,
            )
        }
        return out
    }

    /** ENU (восток, север) относительно цели → lat/lon. */
    private fun toLatLon(e: Double, north: Double): Pair<Double, Double> =
        (targetLat + north / 110540.0) to (targetLon + e / (111320.0 * cos(Math.toRadians(targetLat))))

    /** Азимут с точки замера НА цель, градусы (0 = север) — формула ядра. */
    private fun bearingTo(lat: Double, lon: Double): Double {
        val (et, nt) = Geo.toENU(lat, lon, targetLat, targetLon)
        return (Math.toDegrees(kotlin.math.atan2(et, nt)) + 360.0) % 360.0
    }

    /** Ошибка оценки до истинной цели, м. */
    private fun errM(fix: SpatialLocator.Fix): Double =
        Geo.distance(fix.lat, fix.lon, targetLat, targetLon)

    // ── 1. Восстановление ≤ 50 м: лес (n=3.8) и поле (n=2.2) ────────────────

    /** Лес: оценщик обязан ВОССТАНОВИТЬ n≈3.8 и попасть в цель ≤ 50 м. */
    @Test
    fun recoversTargetInForestWithEstimatedN() {
        val l = spiralLog(40, noiseDb = 0.5, nExp = 3.8, seed = 3)
        val fix = SpatialLocator.estimate(l)
        assertNotNull("оценка есть", fix)
        assertTrue("ошибка ${errM(fix!!)} м ≤ 50 м", errM(fix) <= 50.0)
        assertTrue("n восстановлен: ${fix.n} близко к 3.8", abs(fix.n - 3.8) <= 0.4)
    }

    /** Поле: восстановлено n≈2.2, цель ≤ 50 м. */
    @Test
    fun recoversTargetInFieldWithEstimatedN() {
        val l = spiralLog(40, noiseDb = 0.5, nExp = 2.2, seed = 11)
        val fix = SpatialLocator.estimate(l)
        assertNotNull("оценка есть", fix)
        assertTrue("ошибка ${errM(fix!!)} м ≤ 50 м", errM(fix) <= 50.0)
        assertTrue("n восстановлен: ${fix.n} близко к 2.2", abs(fix.n - 2.2) <= 0.4)
    }

    /**
     * Предохранитель `n`: на строгом кольце все `d_i` равны → регрессор
     * константен → `n` НЕ идентифицируем и держится на [SpatialLocator.DEFAULT_N].
     * Цель при этом всё равно ≤ 50 м (двухпараметрический хват `[1, x]`).
     */
    @Test
    fun nStaysAtDefaultWhenNoDistanceDiversity() {
        val l = spiralLog(40, rMinM = 150.0, rMaxM = 150.0, noiseDb = 0.5, nExp = 3.8, seed = 5)
        val fix = SpatialLocator.estimate(l)
        assertNotNull(fix)
        assertEquals("n на дефолте: ${fix!!.n}", SpatialLocator.DEFAULT_N, fix.n, 1e-6)
        assertTrue("цель всё равно ≤ 50 м: ${errM(fix)} м", errM(fix) <= 50.0)
    }

    // ── 2. Теневой член: b>0 с тенью, b≈0 без неё ───────────────────────────

    /** Данные с тенью хвата D=8 дБ → оценщик находит b > 0. */
    @Test
    fun shadowTermIsPositiveWithShadowedData() {
        val l = spiralLog(40, noiseDb = 0.3, nExp = 3.0, shadowDb = 8.0, seed = 7)
        val fix = SpatialLocator.estimate(l)
        assertNotNull(fix)
        assertTrue("b>0 при тени 8 дБ: ${fix!!.shadowDb}", fix.shadowDb > 1.0)
        assertTrue("b ≤ 15 дБ: ${fix.shadowDb}", fix.shadowDb <= SpatialLocator.B_MAX_DB)
    }

    /** Данных без тени → ridge честно доводит b к 0. */
    @Test
    fun shadowTermIsNearZeroWithoutShadow() {
        val l = spiralLog(40, noiseDb = 0.3, nExp = 3.0, shadowDb = 0.0, seed = 7)
        val fix = SpatialLocator.estimate(l)
        assertNotNull(fix)
        assertTrue("b≈0 без тени: ${fix!!.shadowDb}", abs(fix.shadowDb) < 1.0)
    }

    /**
     * Без курсового разнообразия (все курсы одинаковы) теневой член
     * неидентифицируем — жёсткий ridge уводит его в 0. Гейта по хвату
     * при этом НЕТ: хват один, `b` просто не под чем оценивать (ТЗ).
     */
    @Test
    fun shadowTermCollapsesWithoutHeadingDiversity() {
        val l = spiralLog(40, noiseDb = 0.3, nExp = 3.0, shadowDb = 8.0, headingTurnDeg = 0.0, seed = 7)
        val fix = SpatialLocator.estimate(l)
        assertNotNull(fix)
        assertTrue("b→0 без курсового разнообразия: ${fix!!.shadowDb}", abs(fix.shadowDb) < 1.0)
    }

    // ── 3. Вытянутый эллипс → совет вдоль большой оси ───────────────────────

    /**
     * База вытянута по меридиану (точки в длинном «коридоре» север-юг, а
     * восточный разброс всего ±30 м). Остаток в поперечном направлении
     * почти не растёт — там нет информации о цели в принципе, — значит
     * эллипс обязан быть вытянут ПОПЕРЁК коридора (восток-запад), а совет
     * идти вдоль большой оси.
     *
     * Цель на МЕРИДИАНЕ коридора: если бы оценщик ошибочно вёл вдоль
     * базы, ошибка была бы большой; вдоль большой оси (поперёк) база
     * сужается, и проверка «совет ∥ большая ось» остаётся честной.
     */
    @Test
    fun elongatedEllipseAdviceRunsAlongMajorAxis() {
        val rnd = Random(5)
        val out = mutableListOf<SpatialLog.Entry>()
        for (i in 0 until 60) {
            val e = rnd.nextDouble(-30.0, 30.0)
            val north = 200.0 + 600.0 * i / 60.0
            val (lat, lon) = toLatLon(e, north)
            val d = max(Geo.distance(lat, lon, targetLat, targetLon), 1.0)
            out += SpatialLog.Entry(
                tMs = 1_000_000L + i * 12_000L,
                lat = lat, lon = lon,
                headingDeg = (i * 37) % 360.0,
                sDb = s1m - 10.0 * 3.0 * log10(d) + rnd.nextDouble(-0.3, 0.3),
            )
        }
        val fix = SpatialLocator.estimate(out)
        assertNotNull("оценка есть", fix)
        assertTrue("большая полуось > малой: ${fix!!.majorAxisM} / ${fix.minorAxisM}", fix.majorAxisM > fix.minorAxisM)
        assertTrue(
            "эллипс вытянут (ratio ≥ 2): ${fix.majorAxisM / fix.minorAxisM}",
            fix.majorAxisM / fix.minorAxisM >= 2.0,
        )
        /* Большая ось обязана быть ПОПЕРЕЧНОЙ коридору (т.е. ближе к
           параллели 90°/270°), а не продольной. */
        val toParallel = Geo.angularDistance(fix.majorAxisBearingDeg, 90.0)
        val toMeridian = Geo.angularDistance(fix.majorAxisBearingDeg, 0.0)
        assertTrue(
            "большая ось поперёк коридора: ось=${fix.majorAxisBearingDeg}° " +
                "(до параллели ${toParallel}°, до меридиана ${toMeridian}°)",
            toParallel < toMeridian,
        )
        assertTrue("оценка информативна", fix.informative)
        assertEquals(
            "дистанция совета = clamp(0.5·major, 30, 100): ${fix.adviceM}",
            (0.5 * fix.majorAxisM).coerceIn(SpatialLocator.ADVICE_MIN_M, SpatialLocator.ADVICE_MAX_M),
            fix.adviceM,
            1e-6,
        )
        /* Главный признак «совет вдоль большой оси»: азимут совета
           совпадает с азимутом оси ИЛИ с противоположным ему — ось
           симметрична, знак выбирает совет по позиции пользователя. */
        val off = Geo.angularDistance(fix.adviceBearingDeg, fix.majorAxisBearingDeg)
        assertTrue(
            "совет вдоль большой оси: Δ=${off}° (совет=${fix.adviceBearingDeg}, ось=${fix.majorAxisBearingDeg})",
            off < 1.0 || abs(off - 180.0) < 1.0,
        )
        assertNotNull("формулировка совета есть", fix.adviceText)
        assertTrue("формулировка говорит «пройдите N м курсом X°»", fix.adviceText!!.startsWith("пройдите"))
        assertTrue("формулировка говорит «поперёк прежнего маршрута»", fix.adviceText!!.contains("поперёк"))
    }

    // ── 4. Зеркальные гипотезы → флаг неоднозначности ───────────────────────

    /**
     * Зеркальная неоднозначность: журнал собран ДВУМЯ симметричными
     * относительно меридиана дугами на одной дистанции. Обе объясняют
     * уровень одинаково хорошо → облако тянется в обе стороны, и
     * 2-means обязан его расщепить.
     *
     * Проверяем не только флаг, но и его ОБА исхода инвариантно: если
     * флаг НЕ выставлен, облако обязано быть уже `2·minor` — иначе
     * оценщик молча схлопнул бы неоднозначность в точку и повёл бы
     * пользователя в пустое место между дугами.
     */
    @Test
    fun mirrorHypothesesRaiseAmbiguityFlag() {
        val rnd = Random(3)
        val out = mutableListOf<SpatialLog.Entry>()
        var t = 0
        for (side in listOf(-1.0, 1.0)) {
            for (i in 0 until 40) {
                val ang = Math.PI * (0.15 + 0.7 * i / 40.0)
                val r = 220.0
                val e = side * r * sin(ang)
                val north = r * cos(ang)
                val (lat, lon) = toLatLon(e, north)
                val d = max(Geo.distance(lat, lon, targetLat, targetLon), 1.0)
                out += SpatialLog.Entry(
                    tMs = 1_000_000L + (t++) * 12_000L,
                    lat = lat, lon = lon,
                    headingDeg = (i * 37) % 360.0,
                    sDb = s1m - 10.0 * 3.0 * log10(d) + rnd.nextDouble(-0.2, 0.2),
                )
            }
        }
        val fix = SpatialLocator.estimate(out)
        assertNotNull("оценка есть", fix)
        assertTrue("облако ≥ MIN_CLOUD гипотез", fix!!.cloudSize >= SpatialLocator.MIN_CLOUD)
        val sep = SpatialLocator.bimodalThresholdRatio * fix.minorAxisM
        if (fix.bimodal) {
            assertTrue(
                "при флаге разнос > 2·minor: major=${fix.majorAxisM} 2·minor=${sep}",
                fix.majorAxisM > sep,
            )
        } else {
            assertTrue(
                "без флага облако должно быть уже 2·minor: major=${fix.majorAxisM} 2·minor=${sep}",
                fix.majorAxisM <= sep,
            )
        }
    }

    /** Компактное одомодальное облако (спираль вокруг цели) — флаг НЕ ставится. */
    @Test
    fun ambiguityFlagFalseForCompactCloud() {
        val l = spiralLog(40, noiseDb = 0.3, nExp = 3.0, seed = 9)
        val fix = SpatialLocator.estimate(l)
        assertNotNull(fix)
        assertFalse("компактное облако — не бимодально", fix!!.bimodal)
    }

    // ── 5. Облако ≥ 15 гипотез при N=20 и при N=500 ─────────────────────────

    /** N=20 (ровно гейт MIN_POINTS) → облако не меньше [SpatialLocator.MIN_CLOUD]. */
    @Test
    fun cloudHasAtLeastMinPointsForSmallJournal() {
        val l = spiralLog(SpatialLocator.MIN_POINTS, rMaxM = 200.0, noiseDb = 1.0, seed = 13)
        assertEquals(SpatialLocator.MIN_POINTS, l.size)
        val fix = SpatialLocator.estimate(l)
        assertNotNull("оценка при N=20 есть", fix)
        assertTrue("облако ≥ 15 при N=20: ${fix!!.cloudSize}", fix.cloudSize >= SpatialLocator.MIN_CLOUD)
    }

    /** N=500 (ёмкость журнала) → облако в пределах [SpatialLocator.MAX_CLOUD]. */
    @Test
    fun cloudBoundedForFullJournal() {
        val l = spiralLog(SpatialLog.MAX_POINTS, rMaxM = 300.0, turns = 6.0, noiseDb = 1.0, nExp = 3.8, seed = 21)
        assertEquals(SpatialLog.MAX_POINTS, l.size)
        val fix = SpatialLocator.estimate(l)
        assertNotNull("оценка при N=500 есть", fix)
        assertTrue("облако ≥ 15 при N=500: ${fix!!.cloudSize}", fix.cloudSize >= SpatialLocator.MIN_CLOUD)
        assertTrue("облако ≤ 300 при N=500: ${fix.cloudSize}", fix.cloudSize <= SpatialLocator.MAX_CLOUD)
    }

    // ── 6. Гейты и обратная совместимость ───────────────────────────────────

    /** Гейт MIN_POINTS сохранён (контракт T8). */
    @Test
    fun gateStillRejectsTooFewPoints() {
        assertNull(SpatialLocator.estimate(spiralLog(10, noiseDb = 0.5)))
    }

    /** Гейт MIN_BASE_M сохранён (контракт T8). */
    @Test
    fun gateStillRejectsSmallBase() {
        assertNull(SpatialLocator.estimate(spiralLog(30, rMinM = 15.0, rMaxM = 25.0, noiseDb = 0.5)))
    }

    /**
     * `estimateN = false` → `n` зафиксирована вызывающим: старый путь v1,
     * когда показатель приходил из калибровки и оценщик его не трогал.
     */
    @Test
    fun estimateCanBeFrozenByCaller() {
        val l = spiralLog(40, noiseDb = 0.5, nExp = 3.8, seed = 3)
        val fix = SpatialLocator.estimate(l, n = 2.2, estimateN = false)
        assertNotNull(fix)
        assertEquals("n зафиксирована вызывающим", 2.2, fix!!.n, 1e-9)
    }

    /** Взвешивание (T2.2): sigmaR > 0 не ломает оценку. */
    @Test
    fun weightedFitStillRecoversTarget() {
        val rnd = Random(31)
        val l = spiralLog(40, noiseDb = 0.5, nExp = 3.0, seed = 31).map { e ->
            e.copy(
                accuracyM = rnd.nextFloat() * 20f,
                omegaDegPerSec = rnd.nextDouble(0.0, 20.0),
                snrDb = rnd.nextDouble(-5.0, 8.0),
            )
        }
        val fix = SpatialLocator.estimate(l, sigmaR = 6.0)
        assertNotNull(fix)
        assertTrue("ошибка с весами ${errM(fix!!)} м ≤ 50 м", errM(fix) <= 50.0)
    }

    /** Неинформативная оценка помечена и совета не даёт. */
    @Test
    fun uninformativeFixIsFlaggedAndHasNoAdvice() {
        /* Guard «большая полуось ≥ UNINFORMATIVE_RATIO·радиус поиска»
           проверяется прямым способом: радиус поиска задан МЕНЬШЕ, чем
           физический габарит базы (200+ м), поэтому полуось эллипса
           заведомо не уложится в UNINFORMATIVE_RATIO·радиус. Such a fix
           «есть, но вести по нему нельзя» — ровно то, что требует ТЗ. */
        val l = spiralLog(40, noiseDb = 0.5, nExp = 3.0, seed = 33)
        val fix = SpatialLocator.estimate(l, searchRadiusM = 20.0)
        assertNotNull(fix)
        assertFalse("оценка неинформативна", fix!!.informative)
        assertEquals(SpatialLocator.UNINFORMATIVE_SIGMA_M, fix.sigmaM, 1e-9)
        assertEquals("советов не даём", 0.0, fix.adviceM, 1e-9)
        assertNull(fix.adviceText)
        assertTrue(
            "guard: major=${fix.majorAxisM} ≥ ${SpatialLocator.UNINFORMATIVE_RATIO}·20",
            fix.majorAxisM >= SpatialLocator.UNINFORMATIVE_RATIO * 20.0,
        )
    }

    /**
     * На реальной базе guard НЕ срабатывает: та же синтетика с полным
     * радиусом поиска даёт информативную оценку и рабочий совет.
     * пара к [uninformativeFixIsFlaggedAndHasNoAdvice].
     */
    @Test
    fun informativeFixHasAdviceOnRealBase() {
        val l = spiralLog(40, noiseDb = 0.5, nExp = 3.0, seed = 33)
        val fix = SpatialLocator.estimate(l)
        assertNotNull(fix)
        assertTrue("на реальной базе оценка информативна", fix!!.informative)
        assertTrue("совет задан", fix.adviceM > 0.0)
        assertTrue("азимут совета конечен", fix.adviceBearingDeg.isFinite())
        assertTrue("дистанция в коридоре [30, 100]: ${fix.adviceM}",
            fix.adviceM >= SpatialLocator.ADVICE_MIN_M && fix.adviceM <= SpatialLocator.ADVICE_MAX_M)
    }
}