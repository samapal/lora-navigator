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
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.loranav.core.NavState
import com.example.loranav.maps.MapDownloader
import com.example.loranav.maps.MapsFeature
import com.example.loranav.maps.TileFileServer
import com.example.loranav.maps.TileStore
import com.example.loranav.mesh.MeshtasticBle
import com.example.loranav.mesh.MeshtasticUsb

import com.example.loranav.service.NavigatorService
import androidx.work.WorkManager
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

    /* ── Офлайн-карты (Block 05): изолированный модуль maps ──
       Логика блоков 01–04 не зависит от этих полей. */
    private var tileServer: TileFileServer? = null
    private var mapsWorkObserved = false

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
            service?.setRotationFusionIsGame(fusionSensorIsGame)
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

        /* Офлайн-карты: при включённом флаге сервер тайлов поднимается
           СИНХРОННО до загрузки WebView (порт уходит в JS через mapsPort).
           При выключенном — сервер не создаётся, порт = 0. */
        startTileServerIfEnabled()

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.setBackgroundColor(0xFF0A0E0A.toInt())
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = WebViewClient()
        web.loadUrl("file:///android_asset/lora-navigator.html")
        setContentView(web)

        // Компас: ROTATION_VECTOR (аппаратный fusion магнитометра+гироскопа).
        // GAME_ROTATION_VECTOR — только как fallback, с пометкой «пеленг недостоверен».
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val rv = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        rotationSensor = rv ?: sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        fusionSensorIsGame = rv == null
        // T1.5: тип сенсораизвестен до bind — сервис принимает его заранее.
        service?.setRotationFusionIsGame(fusionSensorIsGame)

        handleUsbAttachIntent(intent)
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
        /* Офлайн-карты: гасим сервер и отменяем задачи докачки. */
        runCatching { tileServer?.stop() }
        tileServer = null
        runCatching { MapDownloader.cancelAll(this) }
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

    /* T1.5: AxisHold переехал в NavigatorService — состояние компаса
       переживает пересоздание Activity. */
    /**
     * Последняя УСПЕШНО вычисленная склонение, градусы.
     * Кэшируется намеренно: раньше при пропадании GPS-фикса склонение
     * схлопывалось в 0.0, и азимут прыгал на ~11° (средняя полоса России),
     * а потом возвращался — на «моргающем» GPS это выглядело как сбой компаса.
     * Склонение меняется на ~0.1°/год, так что устаревание его не пугает.
     */
    private var cachedDeclination: Double? = null

    /** Точность fusion-датчика из onAccuracyChanged (SENSOR_STATUS_*); null — неизвестно. */
    private var rotationAccuracy: Int? = null

    /** Момент последней строки лога компаса — рейт-лимит диагностики шага 0. */
    private var lastCompassLogMs = 0L

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR &&
            event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR
        ) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)

        // Истинный азимут оси корпуса с поправкой на магнитное склонение.
        // Склонение считаем от последней известной позиции (fix GPS) и КЭШИРУЕМ:
        // пропал фикс — продолжаем по последней, а не обнуляем (прыжок ~11°).
        val pos = service?.engine?.own
        if (pos != null) { lastLat = pos.lat; lastLon = pos.lon }
        val lat = lastLat; val lon = lastLon
        val declination = if (lat != null && lon != null) {
            runCatching {
                GeomagneticField(
                    lat.toFloat(), lon.toFloat(), 0f, System.currentTimeMillis(),
                ).declination.toDouble()
            }.getOrNull()?.also { cachedDeclination = it } ?: cachedDeclination ?: 0.0
        } else cachedDeclination ?: 0.0

        /* T1.5: расчёт азимута (гистерезис оси + угловой EMA) живёт В СЕРВИСЕ —
           состояние компаса переживает пересоздание Activity. Здесь только
           форвард сырой матрицы; рейт-лимит ~15 Гц остаётся на стороне Activity. */
        val absR8 = kotlin.math.abs(rotationMatrix[8])
        val now = System.currentTimeMillis()
        if (now - lastSentHeadingMs >= HEADING_MIN_INTERVAL_MS) {
            lastSentHeadingMs = now
            service?.onRotationMatrix(rotationMatrix.copyOf(), absR8, declination, now)
            // Шаг 0 диагностики: какой сенсор, точность, наклон.
            // Log.w — на MIUI/LineageOS debug-логи режутся политикой прошивки.
            if (now - lastCompassLogMs >= COMPASS_LOG_INTERVAL_MS) {
                lastCompassLogMs = now
                val raw = service?.engine?.headingDeg
                Log.w(
                    TAG,
                    "compass: az=${raw?.let { "%.1f".format(it) } ?: "—"} " +
                        "absR8=${"%.2f".format(absR8)} " +
                        "game=$fusionSensorIsGame acc=${rotationAccuracy ?: "n/a"} decl=${"%.1f".format(declination)}",
                )
            }
        }
    }

    /**
     * Точность fusion-датчика. Раньше была заглушкой `= Unit`: при
     * SENSOR_STATUS_LOW / UNRELIABLE (размагниченный магнитометр, железо рядом)
     * курс продолжал выглядеть достоверным. Теперь точность доходит до движка
     * и участвует в `compassUntrusted`.
     */
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type != Sensor.TYPE_ROTATION_VECTOR &&
            sensor?.type != Sensor.TYPE_GAME_ROTATION_VECTOR
        ) return
        rotationAccuracy = accuracy
        service?.setRotationAccuracy(accuracy)
        Log.w(
            TAG,
            "compass accuracy: $accuracy " +
                when (accuracy) {
                    SensorManager.SENSOR_STATUS_UNRELIABLE -> "(UNRELIABLE — курсу не верим)"
                    SensorManager.SENSOR_STATUS_ACCURACY_LOW -> "(LOW — нужна калибровка «восьмёрка»)"
                    SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> "(MEDIUM)"
                    SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> "(HIGH)"
                    else -> ""
                },
        )
        /* T1.5: дубль setHeading убран — точность хранится в сервисе
           (setRotationAccuracy) и подмешается на следующем кадре сенсора. */
    }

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
        put("scanBearing", nav.scanBearing ?: JSONObject.NULL)
        // Слепой поиск по сигналу («ПОИСК БЕЗ КООРДИНАТ»): фаза/режим/дистанция
        // и подсказка темпа Скан-360° — для UI и пошаговых инструкций.
        put("blindPhase", nav.blindPhase ?: JSONObject.NULL)
        put("blindMode", nav.blindMode)
        put("blindEst", nav.blindEstDistanceM ?: JSONObject.NULL)
        put("scanPaceHint", nav.scanPaceHint ?: JSONObject.NULL)
        /* Целевой бин «стоп-и-смотри»: БЕЗ этого поля bridge.js всегда получал
           undefined и не показывал «СТРЕЛКА → X°» (проверено на устройстве: 0/24). */
        put("scanTargetBearing", nav.scanTargetBearingDeg ?: JSONObject.NULL)
        put("scanBinsFilled", nav.scanFilledBins)
        /* Всего бинов текущего прогона из native (8 бинов × 45°)
           + фаза прогона: bridge.js больше не хардкодит 24 и не путает
           COARSE/REFINE — берёт фазу из native. */
        put("scanBinsTotal", nav.scanBinsTotal)
        put("scanRunPhase", nav.scanRunPhase ?: JSONObject.NULL)
        put("scanAbortReason", nav.scanAbortReason ?: JSONObject.NULL)
        put("scanDiag", nav.scanDiag ?: JSONObject.NULL)
        /* Пассивная «живая модель круга» (ПОИСК БЕЗ КООРДИНАТ без скана):
           заполненные бины; null — сбор выключен (bridge.js не рисует). */
        nav.passiveBins?.let { put("passiveBins", it) }
        /* Сырой S + давность: UI показывает рядом со сглаженным — сглаженное
           живёт минуты (EMA по времени), нужно «данные в моменте». */
        nav.rawS?.let { put("rawS", it) }
        nav.rawSAgeMs?.let { put("rawSAge", it) }
        /* Относительный сектор (φ модели − курс): «маяк СПЕРЕДИ/СПРАВА/СЗАДИ/СЛЕВА».
           Считается каждый тик — при повороте на месте пакетов нет. */
        nav.relativeBearingDeg?.let { put("relBearing", it) }
        nav.relativeSector?.let { put("relSector", it) }
        /* Компас: честный статус (нет магнитометра / LOW-точность / залипание). */
        put("compassUntrusted", nav.compassUntrusted)
        nav.compassNote?.let { put("compassNote", it) }
        /* Счётчики источников направления ОТДЕЛЬНО — чтобы «нав.бины 3/8» не
           читалось как «всего 8 точек навигации». */
        put("gradSamples", nav.gradientSamples)
        put("gradBase", nav.gradientBaseM)
        put("rayCount", nav.rayCount)
        nav.rayFixSigmaM?.let { put("raySigma", it) }
        /* T7: разнос базы лучей («лучи K/6 (разнос D°)»), независимый флаг
           точности курса и источник стрелки («источник STR») — UI показывает,
           КЕМ и НАСКОЛЬКО достоверно ведётся пеленг. */
        put("raySpread", nav.raySpreadDeg)
        put("headingAccUnreliable", nav.headingAccuracyUnreliable)
        put("bearingSource", nav.bearingSource ?: JSONObject.NULL)
        /* T3.3: расхождение независимых источников пеленга — бейдж
           #divbadge в bridge.js (на ходу advice не читают). */
        put("bearingSpreadDeg", nav.bearingSpreadDeg)
        put("bearingDivergent", nav.bearingDivergent)
        /* T3.3.4: расшатанное крепление пеленгатора — тот же класс «действия
           пользователя», бейдж #mountbadge в bridge.js. */
        put("mountSuspect", nav.mountSuspect)
        /* P6: прозрачность ведомого скана — ETA, MOVE (стрелка ползёт),
           ALIGN (несовмещение курса с центром бина). */
        put("scanEtaMs", nav.scanEtaMs)
        put("scanMoving", nav.scanMoving)
        nav.scanAlignErrDeg?.let { put("scanAlignErr", it) }
        // ── G8: диагностика GO_TO — строка «GPS маяка: σ±N м · возраст N с · …» ──
        nav.positionSats?.let { put("posSats", it) }
        nav.positionSource?.let { put("posSource", it) }
        nav.beaconAgeS?.let { put("posAge", it) }
        nav.lastPositionRxMs.let { if (it > 0) put("posRxMs", it) }
        nav.goToBlockedReason?.let { put("goToBlocked", it) }
        nav.beaconRejectReason?.let { put("beaconReject", it) }
        if (nav.ownCoarseUsed) put("ownCoarseUsed", true)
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
                    // «ПОИСК БЕЗ КООРДИНАТ»: arg = "1"/"0"/"" (toggle). Включает
                    // слепой режим — азимут по сигналу/сканам, GPS маяка игнорируется.
                    "blindToggle" -> {
                        val svc = service ?: return@runOnUiThread
                        val on = if (arg.isBlank()) !svc.engine.blindMode else arg == "1" || arg == "true"
                        svc.engine.setBlindMode(on)
                        Log.d(TAG, "🧭 blindToggle -> $on")
                        toast(if (on) "Поиск без координат: ВКЛ" else "Поиск без координат: ВЫКЛ")
                    }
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
                    /* T3.3: однотап-калибровка «Я в 10 м от маяка, лицом к нему».
                       arg пустой — начать сбор; "0"/"cancel" — отменить.
                       Пакеты копятся в движке, результат применяется сам. */
                    "oneTapCalibrate" -> {
                        val svc = service
                        if (svc != null) {
                            val msg = if (arg == "0" || arg == "cancel") {
                                svc.cancelOneTapCalibration()
                                "ОДНОТАП: отменено"
                            } else {
                                svc.beginOneTapCalibration()
                            }
                            toast(msg)
                        }
                    }
                    /* T3.3.3: сонификация — выключение/включение кнопкой.
                       arg пустой — toggle; "1"/"0" — явная установка.
                       По умолчанию включена (ТЗ: приоритет повышен). */
                    "sonifierToggle" -> {
                        val svc = service
                        if (svc != null) {
                            val on = when (arg) {
                                "1", "true" -> { svc.setSonifier(true); true }
                                "0", "false" -> { svc.setSonifier(false); false }
                                else -> svc.toggleSonifier()
                            }
                            toast(if (on) "Сонификация: ВКЛ" else "Сонификация: ВЫКЛ")
                        }
                    }
                    // T1.6: экспорт JSONL-лога сессии (FileProvider + ACTION_SEND).
                    "shareLog" -> shareSessionLog()
                    /* ── Офлайн-карты (Block 05): изолированные команды моста ──
                       Блоки 01–04 этих веток не касаются. */
                    "mapsPort" -> postToWeb("LN.maps.setPort(${tileServer?.localPort ?: 0})")
                    "mapsToggle" -> toggleMapsFeature()
                    "downloadRegion" -> downloadRegion(arg)
                    "regionList" -> postToWeb("LN.maps.onRegionList(${regionsJson()})")
                    "regionDelete" -> {
                        TileStore(this@MainActivity).deleteRegion(arg)
                        postToWeb("LN.maps.onRegionList(${regionsJson()})")
                    }
                    else -> toast("Неизвестная команда: $command")
                }
            }
        }
    }

    // ── Офлайн-карты (Block 05): изолированные хелперы ──────────────────────────────

    /** Старт TileFileServer при включённом флаге (до загрузки WebView). */
    private fun startTileServerIfEnabled() {
        MapDownloader.init(this)
        if (!MapsFeature.isEnabled(this)) return
        runCatching {
            val server = TileFileServer(TileStore(this))
            server.start()
            tileServer = server
            Log.i(TAG, "maps: сервер тайлов на порту ${server.localPort}")
        }.onFailure {
            Log.w(TAG, "maps: сервер не запущен: ${it.message}")
        }
        observeMapsWork()
    }

    /**
     * Переключение флага: ВКЛ — старт сервера + подписка на прогресс;
     * ВЫКЛ — стоп сервера + отмена всех задач WorkManager + port=0 в JS.
     */
    private fun toggleMapsFeature() {
        val on = MapsFeature.toggle(this)
        if (on) {
            startTileServerIfEnabled()
            observeMapsWork()
        } else {
            runCatching { tileServer?.stop() }
            tileServer = null
            runCatching { MapDownloader.cancelAll(this) }
        }
        val port = tileServer?.localPort ?: 0
        val json = JSONObject().apply {
            put("enabled", on)
            put("port", port)
        }
        postToWeb("LN.maps.onToggle($json)")
    }

    /** Скачивание региона: arg = "lat,lon,sizeKm" (дефолт — Новочеркасск 9×9 км). */
    private fun downloadRegion(arg: String) {
        if (!MapsFeature.isEnabled(this)) {
            toast("Офлайн-карты выключены")
            return
        }
        val parts = arg.split(",")
        val lat = parts.getOrNull(0)?.toDoubleOrNull() ?: MapDownloader.DEFAULT_LAT
        val lon = parts.getOrNull(1)?.toDoubleOrNull() ?: MapDownloader.DEFAULT_LON
        val size = parts.getOrNull(2)?.toDoubleOrNull() ?: MapDownloader.DEFAULT_SIZE_KM
        val key = TileStore.Region.makeKey(lat, lon, size)
        MapDownloader.enqueue(this, key, lat, lon, size)
        observeMapsWork()
        toast("Скачивание региона $key запущено")
    }

    /** Список скачанных регионов для JS (команда regionList). */
    private fun regionsJson(): String {
        val arr = JSONArray()
        TileStore(this).listRegions().forEach { r ->
            arr.put(JSONObject().apply {
                put("key", r.key)
                put("lat0", r.lat0)
                put("lon0", r.lon0)
                put("sizeKm", r.sizeKm)
                put("ready", r.ready)
            })
        }
        return arr.toString()
    }

    /** Прогресс докачки: WorkInfo → LN.onDownloadProgress(p) (0..100). */
    private fun observeMapsWork() {
        if (mapsWorkObserved) return
        mapsWorkObserved = true
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WorkManager.getInstance(this@MainActivity)
                    .getWorkInfosForUniqueWorkFlow(MapDownloader.workName(TileStore.Region.makeKey(
                        MapDownloader.DEFAULT_LAT, MapDownloader.DEFAULT_LON, MapDownloader.DEFAULT_SIZE_KM
                    )))
                    .collectLatest { infos ->
                        infos.forEach { info ->
                            val pct = info.progress.getInt("pct", 0)
                            postToWeb("LN.onDownloadProgress($pct)")
                        }
                    }
            }
        }
    }

    /**
     * T1.6: «Поделиться логом» — последний session-*.jsonl через FileProvider
     * в системный шит ACTION_SEND (почта/мессенджер/файловый менеджер).
     */
    private fun shareSessionLog() {
        val f = service?.latestLogFile()
        if (f == null || !f.exists() || f.length() == 0L) {
            toast("Лог сессии пуст — дождитесь пакетов маяка")
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(
                this, "$packageName.fileprovider", f,
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "LoRa Navigator session log")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Поделиться логом сессии"))
        }.onFailure {
            toast("Экспорт лога не удался: ${it.message}")
        }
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

        /** Рейт-лимит строки лога компаса (шаг 0 диагностики), мс. */
        private const val COMPASS_LOG_INTERVAL_MS = 2_000L
    }
}