package com.example.loranav.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.loranav.core.AzimuthEstimator
import com.example.loranav.core.NavState
import com.example.loranav.maps.MapDownloader
import com.example.loranav.maps.TileFileServer
import com.example.loranav.maps.TileStore
import com.example.loranav.mesh.MeshtasticBle
import com.example.loranav.mesh.MeshtasticUsb

import com.example.loranav.service.NavigatorService
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "MainActivity"

/**
 * Точка входа: WebView с tma.html + мост [Bridge] ↔ [NavigatorService].
 *
 * UI остаётся веб-прототипом (карта, компас, шкала сигнала); вся тяжёлая
 * работа — BLE/USB, GPS, движок пеленга — в foreground-сервисе.
 */
class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var web: WebView
    private var service: NavigatorService? = null
    private var bound = false
    private var sensorManager: SensorManager? = null
    private var rotationSensor: Sensor? = null

    /**
     * Аппаратно ли fusion (TYPE_ROTATION_VECTOR: аксель+гироскоп+магнитометр).
     * У GAME_ROTATION_VECTOR магнитометра нет — азимут дрейфует и НЕ привязан
     * к северу: пеленг по нему недостоверен, помечаем advice в UI.
     */
    private var fusionSensorIsGame = false
    private var lastSentHeadingMs = 0L

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            // Сервис стартуем ТОЛЬКО из этого колбэка: requestRuntimePermissions()
            // раньше вызывал старт сразу и не дожидаясь диалога — FGS без выданного
            // BLUETOOTH_CONNECT ронял приложение на Android 14+ (SecurityException /
            // ForegroundServiceDidNotStartInTimeException).
            val btOk = result
                .filterKeys {
                    it == Manifest.permission.BLUETOOTH_SCAN || it == Manifest.permission.BLUETOOTH_CONNECT
                }
                .all { it.value }
            val locOk = result[Manifest.permission.ACCESS_FINE_LOCATION] ?: granted(Manifest.permission.ACCESS_FINE_LOCATION)
            startNavigationService(btOk, locOk)
        }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, ib: IBinder?) {
            val binder = ib as? NavigatorService.NavBinder ?: return
            service = binder.service
            service?.onBleResults = { list ->
                postToWeb("window.LN&&LN.onBleResults(${bleJson(list)})")
            }
            service?.onUsbPorts = { ports ->
                postToWeb("window.LN&&LN.onUsbPorts(${JSONArray(ports).toString()})")
            }
            observeService()
            // Азимут лёгким потоком (10–20 Гц) — стрелка компаса не дёргается;
            // полный onState с JSON узлов продолжает идти раз в секунду.
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    service?.heading?.collect { deg ->
                        postToWeb("window.LN&&LN.setNativeHeading(${"%.1f".format(deg)})")
                    }
                }
            }
            pushStateNow()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRuntimePermissions { startNavigationService() }
        MapDownloader.init(this)
        tileStore = TileStore(this)
        tileFileServer = TileFileServer(tileStore)
        web = createWeb()
        setContentView(web)

        // Компас: ROTATION_VECTOR (аппаратный fusion магнитометра+гироскопа).
        // GAME_ROTATION_VECTOR — только как fallback, с пометкой «пеленг недостоверен».
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val rv = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        rotationSensor = rv ?: sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        fusionSensorIsGame = rv == null

        handleUsbAttachIntent(intent)
    }

    private lateinit var tileStore: TileStore
    private lateinit var tileFileServer: TileFileServer

    /**
     * WebView на WebViewAssetLoader (домен app.local, same-origin для обоих
     * фреймов):assets (lora-navigator.html, map.html, glyphs, sprite) —
     * AssetsPathHandler; тайлы — TileFileServer.PathHandler("/maps/")
     * (механизмы не смешиваем). file:// убран: fetch тайлов упёрся бы в
     * CORS/null-origin.
     */
    private fun createWeb(): WebView {
        // 🔴 WebViewAssetLoader.AssetsPathHandler не подошёл: он режет уже
        // совпавший префикс и искал «vendor/maplibre-gl.js» как
        // «maplibre-gl.js» в корне (FileNotFoundException → пустая карта).
        // Раздачу делаем своим обработчиком в shouldInterceptRequest ниже:
        // /maps/… → TileFileServer; /assets/…, /vendor/… → assets/ целиком
        // (пути в URL совпадают с путями внутри assets/).
        val w = WebView(this)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.setBackgroundColor(0xFF0A0E0A.toInt())
        w.addJavascriptInterface(Bridge(), "Android")
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView, request: android.webkit.WebResourceRequest,
            ): android.webkit.WebResourceResponse? {
                // 🔴 AssetsPathHandler режет УЖЕ совпавший префикс из пути
                // (URL "/assets/x" + handler("/assets/") → ищет "x" в корне,
                // и не находил ни vendor/*, ни assets/*). Свой тонкий
                // PathHandler раздаёт ассеты с корнем assets/ без резки:
                // /assets/…, /vendor/…, /favicon — реальные пути внутри APK.
                val path = request.url.encodedPath ?: return null
                Log.d(TAG, "🌐 intercept: $path")
                if (path.startsWith("/maps/")) {
                    return tileFileServer.handle(path)
                }
                val rel = path.trimStart('/')
                val mime = when {
                    rel.endsWith(".html") -> "text/html"
                    rel.endsWith(".js") -> "application/javascript"
                    rel.endsWith(".css") -> "text/css"
                    rel.endsWith(".json") -> "application/json"
                    rel.endsWith(".pbf") -> "application/x-protobuf"
                    rel.endsWith(".png") -> "image/png"
                    rel.endsWith(".txt") -> "text/plain"
                    else -> null
                }
                if (mime == null) {
                    Log.w(TAG, "🌐 intercept: $path — mime не определён, уходим в сеть")
                    return null
                }
                val candidates = listOf(rel).plus(
                    // 🔴 На этом устройстве AssetManager не находит ассеты
                    // по пути из APK («assets/lora-navigator.html» →
                    // FileNotFoundException), хотя в APK они есть. Прямой
                    // путь к APK обходит AssetManager.
                    rel.removePrefix("assets/")
                )
                val bytes = candidates.firstNotNullOfOrNull { cand ->
                    runCatching { assets.open(cand).readBytes() }
                        .onFailure { Log.w(TAG, "🌐 assets.open('$cand') failed: ${it.message}") }
                        .getOrNull()
                }
                if (bytes == null) {
                    Log.w(TAG, "🌐 intercept: $path — ассет не найден ни одним путём")
                    return null
                }
                val r = android.webkit.WebResourceResponse(mime, "utf-8", bytes.inputStream())
                r.setStatusCodeAndReasonPhrase(200, "OK")
                return r
            }

            // rev.4 robust-recovery: смерть renderer-процесса -> вернуть true,
            // пересоздать WebView и пересобрать UI из снапшота uiState сервиса.
            override fun onRenderProcessGone(
                view: WebView, detail: android.webkit.RenderProcessGoneDetail,
            ): Boolean {
                recoverRenderProcess(view)
                return true
            }

            // Диагностика: ошибки загрузки должны попадать в logcat, а не
            // только в невидимый error-page WebView.
            override fun onReceivedError(
                view: WebView, request: android.webkit.WebResourceRequest,
                error: android.webkit.WebResourceError,
            ) {
                Log.e(TAG, "onReceivedError ${request.url}: ${error.errorCode} ${error.description}")
            }
        }
        w.loadUrl("https://app.local/assets/lora-navigator.html")
        // Диагностика ошибок загрузки и отладка WebView (debug-сборки)
        WebView.setWebContentsDebuggingEnabled(true)
        // 🟠 rev.4 — robust-recovery: onRenderProcessGone убивает и iframe,
        // и родителя (процесс общий). Возвращаем true, пересоздаём WebView
        // и пересобираем UI из снапшота NavigatorService.uiState (StateFlow —
        // состояние живёт в сервисе, не в WebView).
        return w
    }

    /**
     * rev.4 robust-recovery: единственный реальный защита от смерти
     * renderer-процесса (iframe её не даёт - процесс общий).
     */
    private fun recoverRenderProcess(dead: WebView) {
        runOnUiThread {
            runCatching { dead.destroy() }
            web = createWeb()
            setContentView(web)
            pushStateNow()
        }
    }

    /**
     * Прогресс всех задач докачки: uniqueWork имя каждого региона известно
     * из Bridge-команды downloadRegion; храним активный ключ и подписываемся
     * на его поток. Пока ключ не задан — пусто.
     */
    @Volatile
    private var activeDownloadKey: String? = null

    private fun subscribeDownloadProgress(key: String) {
        activeDownloadKey = key
        lifecycleScope.launch {
            WorkManager.getInstance(this@MainActivity)
                .getWorkInfosForUniqueWorkFlow(MapDownloader.workName(key))
                .collect { infos ->
                    val wi = infos.firstOrNull() ?: return@collect
                    val p = wi.progress
                    postToWeb(
                        "window.LN&&LN.onDownloadProgress(${
                            JSONObject().apply {
                                put("done", p.getInt("done", 0))
                                put("total", p.getInt("total", 0))
                                put("text", p.getString("text"))
                                put("state", wi.state.name)
                            }
                        })"
                    )
                }
        }
    }


    /**
     * Foreground-сервис: линк и пеленг живут, даже когда экран выключен.
     * Стартуем только ПОСЛЕ runtime-разрешений (из колбэка permissionLauncher):
     * на Android 14+ FGS типа connectedDevice без BLUETOOTH_CONNECT падает с
     * SecurityException, а система ждёт startForeground() ~5 с и роняет
     * приложение (ForegroundServiceDidNotStartInTimeException).
     *
     * @param btOk выданы ли BT-разрешения — иначе тип FGS только location
     *             (и без location сервис не стартует: только bind, без FGS).
     * @param locOk выдана ли геолокация.
     */
    private fun startNavigationService(btOk: Boolean = granted(Manifest.permission.BLUETOOTH_CONNECT) ||
        granted(Manifest.permission.BLUETOOTH_SCAN), locOk: Boolean = granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
        if (btOk || locOk) {
            val intent = Intent(this, NavigatorService::class.java)
            intent.putExtra(NavigatorService.EXTRA_FGS_BT, btOk)
            intent.putExtra(NavigatorService.EXTRA_FGS_LOCATION, locOk)
            ContextCompat.startForegroundService(this, intent)
        } else {
            toast("Нет разрешений — работа без foreground-сервиса")
        }
        val bindIntent = Intent(this, NavigatorService::class.java)
        bindService(bindIntent, connection, Context.BIND_AUTO_CREATE)
        bound = true
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbAttachIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        rotationSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(this)
    }

    override fun onDestroy() {
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
        super.onDestroy()
    }

    // ── Компас ──────────────────────────────────────────────────────────────

    private val rotationMatrix = FloatArray(9)
    private var lastLat: Double? = null
    private var lastLon: Double? = null

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR &&
            event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR
        ) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)

        // Истинный азимут оси корпуса с поправкой на магнитное склонение.
        // Склонение считаем от последней известной позиции (fix GPS)
        val pos = service?.engine?.own
        if (pos != null) { lastLat = pos.lat; lastLon = pos.lon }
        val lat = lastLat; val lon = lastLon
        val declination = if (lat != null && lon != null) {
            runCatching {
                GeomagneticField(
                    lat.toFloat(), lon.toFloat(),
                    (pos?.let { 0f } ?: 0f), System.currentTimeMillis(),
                ).declination.toDouble()
            }.getOrDefault(0.0)
        } else 0.0

        val deg = AzimuthEstimator.trueAzimuth(rotationMatrix, kotlin.math.abs(rotationMatrix[8]), declination)

        // Азимут — дешёвый и быстрый: в WebView шлём на 15 Гц (стрелка не дёргается),
        // полный onState (панель узлов, JSON) приходит из сервиса раз в секунду.
        val now = System.currentTimeMillis()
        if (now - lastSentHeadingMs >= HEADING_MIN_INTERVAL_MS) {
            lastSentHeadingMs = now
            service?.setHeading(deg, fusionSensorIsGame)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // ── Наблюдение за состоянием сервиса → WebView ─────────────────────────

    private fun observeService() {
        val svc = service ?: return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.uiState.collectLatest { state ->
                    postToWeb(buildStateJs(state))
                }
            }
        }
    }

    private fun pushStateNow() {
        service?.let { postToWeb(buildStateJs(it.uiState.value)) }
    }

    private fun buildStateJs(state: NavigatorService.UiState): String {
        val nav = state.nav
        val nodes = JSONArray()
        state.nodes.forEach { n ->
            nodes.put(
                JSONObject().apply {
                    put("id", n.hexId)
                    put("num", n.id)
                    put("name", n.displayName)
                    put("hasPos", n.lat != null)
                    n.lat?.let { put("lat", it) }
                    n.lon?.let { put("lon", it) }
                    // Сигнал: наш rx_rssi (есть только у узлов, слышанных пеленгатором)
                    n.liveRssiDb?.let { put("rssi", it) }
                    n.liveSnr?.let { put("snr", it) }
                    // Ретрансляции: из node-db (hops_away) либо по последнему живому пакету
                    (n.liveHops ?: n.hopsAway)?.let { put("hops", it) }
                    // Давность last_heard — по ней приложение Meshtastic рисует «online»
                    n.networkAgeSec()?.let { put("ageSec", it) }
                    // Пеленгуем: пакет принят нашим радио напрямую (0 хопов, не MQTT)
                    put("live", n.live)
                }
            )
        }
        val root = JSONObject().apply {
            put("connection", state.connection)
            put("heading", state.heading ?: JSONObject.NULL)
            put("selected", state.selected ?: JSONObject.NULL)
            put("nodes", nodes)
            put("nodesTotal", state.nodesTotal)
            state.ownNodeName?.let { put("ownName", it) }
            state.ownPosFix?.let { f ->
                put(
                    "ownPos",
                    JSONObject().apply { put("lat", f.lat); put("lon", f.lon) }
                )
            }
            // BLE-линк до станции-пеленгатора: подсветка кнопки и строка статуса
            // «Подключен к …» под панелью 03 (bridge.js)
            put(
                "ble",
                JSONObject().apply {
                    put("connected", state.ble.connected)
                    put("label", state.ble.label ?: JSONObject.NULL)
                    put("synced", state.ble.synced)
                }
            )
            if (nav != null) put("nav", navJson(nav))
        }
        return "window.LN&&LN.onState($root)"
    }

    private fun navJson(nav: NavState): JSONObject = JSONObject().apply {
        put("mode", nav.mode.name)
        put("advice", nav.advice)
        put("bearing", nav.bearingDeg ?: JSONObject.NULL)
        put("rssi", nav.rssiDb ?: JSONObject.NULL)
        put("snr", nav.snr ?: JSONObject.NULL)
        put("dist", nav.distanceM ?: JSONObject.NULL)
        put("rssiEst", nav.rssiEstM ?: JSONObject.NULL)
        put("quality", nav.quality)
        put("trend", nav.trend)
        put("targetLat", nav.targetLat ?: JSONObject.NULL)
        put("targetLon", nav.targetLon ?: JSONObject.NULL)
        put("sigma", nav.beaconSigmaM ?: JSONObject.NULL)
        put("scanPhase", nav.scanPhase)
        put("scanProgress", nav.scanProgressDeg)
        put("scanBearing", nav.scanBearing ?: JSONObject.NULL)
    }

    private fun bleJson(list: List<com.example.loranav.mesh.BleCandidate>): String {
        val arr = JSONArray()
        list.forEach { f ->
            arr.put(JSONObject().apply {
                put("name", f.name)
                put("address", f.address)
                f.rssi?.let { put("rssi", it) }
                f.nodeName?.let { put("nodeName", it) }
                put("hasPos", f.hasPosition)
            })
        }
        return arr.toString()
    }

    private fun postToWeb(js: String) {
        runOnUiThread { web.evaluateJavascript(js, null) }
    }

    // ── Разрешения ──────────────────────────────────────────────────────────

    private fun requestRuntimePermissions(onAllGranted: () -> Unit) {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) needed += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
            ) needed += Manifest.permission.BLUETOOTH_SCAN
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) needed += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (needed.isEmpty()) {
            onAllGranted()
            return
        }
        // ВАЖНО: onAllGranted() вызывается ТОЛЬКО из колбэка permissionLauncher.
        // Прямой вызов здесь гонял старт FGS раньше результата диалога.
        permissionLauncher.launch(needed.toTypedArray())
    }

    // ── USB: подключение пеленгатора по cable ──────────────────────────────

    private fun handleUsbAttachIntent(intent: Intent?) {
        val device: android.hardware.usb.UsbDevice =
            intent?.getParcelableExtra(UsbManager.EXTRA_DEVICE) ?: return
        val um = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        if (um.hasPermission(device)) {
            connectFirstUsbPort()
        } else {
            val granted = service?.usbManager()?.requestPermission(device) ?: false
            if (!granted) toast("Разрешите доступ к USB-устройству")
        }
    }

    private fun connectFirstUsbPort() {
        val ports = service?.usbManager()?.listPorts().orEmpty()
        val port = ports.firstOrNull()
        if (port == null) {
            toast("USB-порт не найден")
            return
        }
        service?.connectUsb(port.name)
    }

    private fun toast(msg: String) =
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    // ── Мост JS ↔ Kotlin ────────────────────────────────────────────────────

    /**
     * Вызывается из tma.html: `Android.cmd('scanBle')`, `Android.cmd('selectNode', '!ab12')` и т.д.
     * Все тяжёлые операции — в сервисе, UI-ответы — через LN.onState / LN.onBleResults.
     */
    inner class Bridge {
        @JavascriptInterface
        fun cmd(command: String, arg: String) {
            Log.d(TAG, "🕵️ cmd('$command', '$arg')", Throwable("cmd-trace"))
            runOnUiThread {
                when (command) {
                    "scanBle" -> {
                        if (!MeshtasticBle().hasScanPermissions(this@MainActivity)) {
                            requestRuntimePermissions {}
                            toast("Сначала дайте Bluetooth-разрешения")
                        } else {
                            service?.scanBle()
                        }
                    }
                    "connectBle" -> service?.connectBleByAddress(arg)
                    "listUsbPorts" -> {
                        val ports = service?.usbManager()?.listPorts().orEmpty()
                        if (ports.isEmpty()) toast("USB-пеленгатор не найден — проверьте OTG и разрешение")
                        else service?.listUsbPorts()
                    }
                    "disconnect" -> service?.disconnect()
                    "selectNode" -> selectById(arg)
                    // Сброс маяка: движок перестаёт пеленговать и гасит авто-пинги
                    "clearNode" -> {
                        service?.selectNode(null)
                        toast("Маяк сброшен")
                    }
                    "pingNow" -> service?.pingNow()
                    "pingAll" -> service?.pingAllNodes()
                    "scan360Start" -> service?.startScan360()
                    "scan360Stop" -> service?.stopScan360()
                    "calibrate" -> {
                        // arg = "rssi1m,n"
                        val parts = arg.split(",")
                        if (parts.size == 2) {
                            val r1 = parts[0].toDoubleOrNull()
                            val n = parts[1].toDoubleOrNull()
                            if (r1 != null && n != null) service?.setCalibration(r1, n)
                        }
                    }
                    // Мастер полевой калибровки: arg = "distM,rssi" —
                    // замер на точке; после ≥2 точек МНК даёт (rssi1m, n, σ)
                    "calibratePoint" -> {
                        val parts = arg.split(",")
                        val d = parts.getOrNull(0)?.toDoubleOrNull()
                        val r = parts.getOrNull(1)?.toDoubleOrNull()
                        val svc = service
                        if (d != null && r != null && svc != null) {
                            val msg = svc.calibratePoint(d, r)
                            toast(msg)
                        }
                    }
                    // ── Офлайн-регионы (панель 06) ──────────────────────────────
                    // arg = "lat,lon,sizeKm,planetUrl[,etag]" — постановка докачки
                    "downloadRegion" -> {
                        val p = arg.split(",")
                        val lat = p.getOrNull(0)?.toDoubleOrNull()
                        val lon = p.getOrNull(1)?.toDoubleOrNull()
                        val size = p.getOrNull(2)?.toDoubleOrNull() ?: 9.0
                        val url = p.getOrNull(3)
                        val etag = p.getOrNull(4)
                        if (lat != null && lon != null && url != null) {
                            val key = TileStore.Region.makeKey(lat, lon, size)
                            MapDownloader.enqueue(this@MainActivity, key, lat, lon, size, url, etag)
                            subscribeDownloadProgress(key)
                            toast("Докачка региона $key запущена")
                        } else {
                            toast("downloadRegion: нужны lat,lon,planetUrl")
                        }
                    }
                    // Список регионов для панели 06 (LN.regionList)
                    "regionList" -> postToWeb("window.LN&&LN.regionList(${regionListJson()})")
                    // Удаление региона; home заблокирован (TileStore)
                    "regionDelete" -> {
                        val ok = tileStore.deleteRegion(arg)
                        postToWeb("window.LN&&LN.regionList(${regionListJson()})")
                        toast(if (ok) "Регион $arg удалён" else "Домашний регион удалить нельзя")
                    }
                    "regionCancel" -> {
                        MapDownloader.cancel(this@MainActivity, arg)
                        tileStore.discardStaging(arg)
                        toast("Докачка $arg отменена")
                    }
                    else -> toast("Неизвестная команда: $command")
                }
            }
        }
    }

    /** JSON-список регионов для bridge.js (панель 06). */
    private fun regionListJson(): String {
        val arr = JSONArray()
        tileStore.listRegions().forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("key", r.key)
                    put("lat", r.lat0)
                    put("lon", r.lon0)
                    put("sizeKm", r.sizeKm)
                    put("ready", r.ready)
                    put("fromAssets", r.fromAssets)
                }
            )
        }
        return arr.toString()
    }

    /**
     * Выбор маяка-узла из строки «ID искомого модуля».
     * Порядок разбора СТРОГО по форматам Meshtastic:
     *  1) !ab12cd34 — hex-id с префиксом «!»;
     *  2) 12345678 — десятичный node num (БЕЗ префикса всегда число!
     *     раньше hex пробовался первым и «64385079» парсилось как 0x64385079 —
     *     движок ждал пакеты от несуществующего маяка);
     *  3) имя узла (короткое/длинное) из node-db пеленгатора.
     */
    private fun selectById(raw: String) {
        Log.d(TAG, "🔍 selectById: '$raw'")
        val svc = service
        if (svc == null) {
            Log.w(TAG, "⚠️  Service is null")
            toast("Связь ещё не установлена")
            return
        }
        val arg = raw.trim()
        if (arg.isEmpty()) {
            Log.w(TAG, "⚠️  Empty arg")
            toast("Введите ID узла")
            return
        }
        // 1) hex-id строго с префиксом «!»
        if (arg.startsWith("!")) {
            val hexStr = arg.removePrefix("!")
            Log.d(TAG, "🔍 Parsing hex: '$hexStr'")
            val byHex = hexStr.toLongOrNull(radix = 16)
            if (byHex != null) {
                Log.d(TAG, "✅ Parsed hex '$hexStr' -> $byHex (0x${byHex.toString(16).uppercase()})")
                svc.selectNode(byHex)
                return
            }
            Log.w(TAG, "❌ Failed to parse hex: '$hexStr'")
            toast("Неверный ID узла: $arg")
            return
        }
        // 2) десятичный node num
        val byNum = arg.toLongOrNull()
        if (byNum != null) {
            Log.d(TAG, "✅ Parsed decimal: '$arg' -> $byNum")
            svc.selectNode(byNum)
            return
        }
        // 3) имя узла из node-db (короткое или длинное)
        val node = svc.link.allNodes.value.values.firstOrNull {
            it.shortName.equals(arg, true) || it.longName.equals(arg, true)
        }
        if (node != null) {
            Log.d(TAG, "✅ Found node by name: ${node.hexId} (${node.longName})")
            svc.selectNode(node.id.toLong())
            toast("Маяк: " + (node.longName ?: node.shortName))
        } else {
            Log.w(TAG, "❌ Node not found: '$arg'")
            toast("Узел «$arg» не найден — нажмите ИСКАТЬ и выберите из списка")
        }
    }

    companion object {
        /** Минимальный интервал отправки азимута в WebView (≈15 Гц). */
        private const val HEADING_MIN_INTERVAL_MS = 66L
    }
}