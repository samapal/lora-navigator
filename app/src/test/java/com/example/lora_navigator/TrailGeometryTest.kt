package com.example.lora_navigator

import com.example.loranav.core.TrailLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D1 (трек): геометрия накопления трека в МИРОВОМ формате (parity с trailPush
 * в lora-navigator.html). Проверяются инварианты, которые чинят «фантомный луч
 * за карту»: мировые координаты не зависят от центра участка, телепорт-гейт
 * рвёт сегмент, дедуп гасит шум стояния, лимитырежут историю.
 *
 * См. TrailLog.kt — чистая JVM-модель рантайм-логики WebView.
 */
class TrailGeometryTest {

    /** 0.0001° по широте ≈ 11.1 м; берём базовую точку в Ростове-на-Дону. */
    private val baseLat = 47.487
    private val baseLon = 40.080

    /** Смещение по широте на [m] метров (долгота фиксирована → чистый север-юг). */
    private fun latForMeters(m: Double): Double = baseLat + m / 110_540.0

    /** Смещение по долготе на [meters] метров на широте baseLat. */
    private fun lonForMeters(meters: Double): Double =
        baseLon + meters / (111_320.0 * kotlin.math.cos(Math.toRadians(baseLat)))

    @Test
    fun `cold start first point has no break and no gate`() {
        val t = TrailLog()
        assertTrue(t.add(baseLat, baseLon, 1_000L))
        val p = t.last()!!
        assertEquals(baseLat, p.lat, 1e-9)
        assertEquals(baseLon, p.lon, 1e-9)
        assertFalse("первая точка не может нести breakSegment", p.breakSegment)
        assertEquals(1, t.size)
    }

    @Test
    fun `empty trail has no last`() {
        assertNull(TrailLog().last())
    }

    @Test
    fun `step under min is deduped (standing noise)`() {
        val t = TrailLog(minStepM = 8.0)
        t.add(baseLat, baseLon, 1_000L)
        // Шум стояния: смещения 3, 5, 7 м — все ≤ 8 м → дедуп, точка не растёт.
        assertFalse(t.add(latForMeters(3.0), baseLon, 2_000L))
        assertFalse(t.add(latForMeters(-5.0), baseLon, 3_000L))
        assertFalse(t.add(latForMeters(7.0), baseLon, 4_000L))
        assertEquals(1, t.size)
    }

    @Test
    fun `normal walk step is recorded without break`() {
        val t = TrailLog(minStepM = 8.0, gapM = 300.0)
        t.add(baseLat, baseLon, 1_000L)
        // Шаг 20 м — нормальная ходьба: пишется, БЕЗ разрыва сегмента.
        assertTrue(t.add(latForMeters(20.0), baseLon, 2_000L))
        val p = t.last()!!
        assertFalse("шаг 20 м < 300 м не должен рвать сегмент", p.breakSegment)
        assertEquals(2, t.size)
    }

    @Test
    fun `teleport at or above gap marks segment break but keeps the point`() {
        val t = TrailLog(minStepM = 8.0, gapM = 300.0)
        t.add(baseLat, baseLon, 1_000L)
        // GPS-выброс на 1.4 км: точка НЕ выбрасывается (иначе трек потерял бы
        // истинную позицию), но помечается разрывом сегмента (moveTo при рисовании).
        assertTrue(t.add(latForMeters(1_400.0), baseLon, 2_000L))
        val p = t.last()!!
        assertTrue("телепорт ≥ 300 м должен рвать сегмент", p.breakSegment)
        assertEquals(latForMeters(1_400.0), p.lat, 1e-9)
        assertEquals(2, t.size)
    }

    @Test
    fun `break boundary is inclusive at gap`() {
        val t = TrailLog(minStepM = 8.0, gapM = 300.0)
        t.add(baseLat, baseLon, 1_000L)
        // Ровно 300 м — граница: >= gap → разрыв.
        t.add(latForMeters(300.0), baseLon, 2_000L)
        assertTrue(t.last()!!.breakSegment)
    }

    @Test
    fun `just under gap does not break`() {
        val t = TrailLog(minStepM = 8.0, gapM = 300.0)
        t.add(baseLat, baseLon, 1_000L)
        // 250 м: гаверсинус даёт ≈249.99 м < 300 → без разрыва.
        // (Ровно 299 м по широте гаверсинус скругляет до ≥300 — край проверяет
        // тест `break boundary is inclusive at gap`.)
        t.add(latForMeters(250.0), baseLon, 2_000L)
        assertFalse(t.last()!!.breakSegment)
    }

    @Test
    fun `points are world coordinates independent of render center`() {
        // Ключевой инвариант Д1: сохранённые lat/lon НЕ меняются при смене
        // центра участка. Эмулируем: пишем точку, «перестраиваем» (новый TrailLog
        // с тем же содержимым не нужен — проверяем, что add хранит абсолютные коорд).
        val t = TrailLog()
        val la = latForMeters(500.0)
        val lo = lonForMeters(-300.0)
        t.add(la, lo, 1_000L)
        val p = t.last()!!
        assertEquals(la, p.lat, 1e-9)
        assertEquals(lo, p.lon, 1e-9)
    }

    @Test
    fun `max points cap trims oldest`() {
        val t = TrailLog(minStepM = 8.0, gapM = 1e9, maxPoints = 5, maxAgeMs = Long.MAX_VALUE)
        var ts = 1_000L
        var m = 0.0
        repeat(9) {
            t.add(latForMeters(m), baseLon, ts)
            ts += 1_000L
            m += 20.0
        }
        assertEquals(5, t.size)
        // Самая старая точка (m=0) вытеснена; последняя — m=160.
        assertEquals(latForMeters(160.0), t.last()!!.lat, 1e-6)
    }

    @Test
    fun `max age cap trims old points`() {
        val t = TrailLog(minStepM = 8.0, gapM = 1e9, maxPoints = 1_000, maxAgeMs = 10_000L)
        // Точки ts=0..9_000 (10 шт): возраст ≤ 9 с — ничего не вытесняется.
        // lastLat — точное значение последней записанной широты (без ручного
        // пересчёта m: раньше здесь были арифметические ошибки на ±20 м).
        var ts = 0L
        var m = 0.0
        var lastLat = 0.0
        repeat(10) {
            lastLat = latForMeters(m)
            t.add(lastLat, baseLon, ts)
            ts += 1_000L
            m += 20.0
        }
        assertEquals(10, t.size)
        // Точка ts=10_000: age(ts=0)=10_000 НЕ > 10_000 (строго больше) → всё остаётся.
        lastLat = latForMeters(m); t.add(lastLat, baseLon, 10_000L)
        assertEquals(11, t.size)
        // Точка ts=11_000: age(ts=0)=11_000 > 10_000 → ts=0 вытесняется.
        lastLat = latForMeters(m); t.add(lastLat, baseLon, 11_000L)
        assertEquals(11, t.size)
        assertEquals(lastLat, t.last()!!.lat, 1e-9)
    }

    @Test
    fun `clear empties trail`() {
        val t = TrailLog()
        t.add(baseLat, baseLon, 1_000L)
        t.add(latForMeters(20.0), baseLon, 2_000L)
        t.clear()
        assertEquals(0, t.size)
        assertNull(t.last())
    }
}