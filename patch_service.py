import io

p = "app/src/main/java/com/example/loranav/service/NavigatorService.kt"
t = io.open(p, encoding="utf-8").read()

# ── startScan360 / stopScan360 → engine ──
old = """    fun startScan360() = engine.scan.start()

    fun stopScan360() = engine.scan.finish()"""
new = """    /** Запустить COARSE-прогон скана (полный круг 45°; refine — автоматически). */
    fun startScan360() = engine.startScan360()

    /** Остановить скан вручную: результат по накопленному (gate может быть LOW). */
    fun stopScan360() = engine.stopScan360()"""
assert old in t, "startScan360"
t = t.replace(old, new, 1)

# ── setHeading: продублировать азимут в скан (кольцо для интерполяции) ──
old = """    fun setHeading(deg: Double, fusionIsGame: Boolean = false) {
        engine.setHeading(deg, fusionIsGame)
        // Лёгкий поток азимута: 10–20 Гц напрямую в WebView без полного onState
        _heading.tryEmit(deg)
    }"""
new = """    fun setHeading(deg: Double, fusionIsGame: Boolean = false) {
        engine.setHeading(deg, fusionIsGame)
        // Кольцо азимута для скана: пакет атрибутируется по heading в момент
        // приёма (интерполяция), поэтому компас должен литься в scan непрерывно.
        engine.scanOnHeading(System.currentTimeMillis(), deg)
        // Лёгкий поток азимута: 10–20 Гц напрямую в WebView без полного onState
        _heading.tryEmit(deg)
    }"""
assert old in t, "setHeading"
t = t.replace(old, new, 1)

io.open(p, "w", encoding="utf-8").write(t)
print("service patched")

# ── engine: публичный мост onHeading ──
p2 = "app/src/main/java/com/example/loranav/core/NavigatorEngine.kt"
s = io.open(p2, encoding="utf-8").read()
old = """    fun setHeading(deg: Double, fusionIsGame: Boolean = false) {
        headingDeg = deg
        headingFusionUnreliable = fusionIsGame
    }"""
new = """    fun setHeading(deg: Double, fusionIsGame: Boolean = false) {
        headingDeg = deg
        headingFusionUnreliable = fusionIsGame
    }

    /** Азимут в кольцо скана (интерполяция heading в момент приёма пакета). */
    fun scanOnHeading(tsMs: Long, deg: Double) = scan.onHeading(tsMs, deg)"""
assert old in s, "setHeading engine"
s = s.replace(old, new, 1)
io.open(p2, "w", encoding="utf-8").write(s)
print("engine bridge added")