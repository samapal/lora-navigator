package com.example.loranav.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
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
import com.example.loranav.core.NavState
import com.example.loranav.mesh.MeshtasticBle
import com.example.loranav.mesh.MeshtasticUsb
import com.example.loranav.service.NavigatorService
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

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

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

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
            pushStateNow()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRuntimePermissions { startNavigationService() }

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.setBackgroundColor(0xFF0A0E0A.toInt())
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = WebViewClient()
        web.loadUrl("file:///android_asset/lora-navigator.html")
        setContentView(web)

        // Компас: ROTATION_VECTOR (адаптивный, с fusion магнитометра+гироскопа)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

        handleUsbAttachIntent(intent)
    }

    /**
     * Foreground-сервис: линк и пеленг живут, даже когда экран выключен.
     * Стартуем только ПОСЛЕ runtime-разрешений: на Android 14+ FGS типа
     * connectedDevice без BLUETOOTH_CONNECT/SCAN падает с SecurityException.
     */
    private fun startNavigationService() {
        val intent = Intent(this, NavigatorService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
        bound = true
    }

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

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR &&
            event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR
        ) return
        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        val orientation = FloatArray(3)
        SensorManager.getOrientation(rotationMatrix, orientation)
        val azimuth = Math.toDegrees(orientation[0].toDouble()).toFloat()
        val deg = ((azimuth + 360f) % 360f).toDouble()
        service?.setHeading(deg)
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
                    put("name", n.longName ?: n.shortName ?: n.hexId)
                    put("hasPos", n.lat != null)
                    n.lat?.let { put("lat", it) }
                    n.lon?.let { put("lon", it) }
                }
            )
        }
        val root = JSONObject().apply {
            put("connection", state.connection)
            put("heading", state.heading ?: JSONObject.NULL)
            put("selected", state.selected ?: JSONObject.NULL)
            put("nodes", nodes)
            state.ownPosFix?.let { f ->
                put(
                    "ownPos",
                    JSONObject().apply { put("lat", f.lat); put("lon", f.lon) }
                )
            }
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
        permissionLauncher.launch(needed.toTypedArray())
        // Сервис стартуем и после отказа — UI нужен, но без BT-скана
        onAllGranted()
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
                    "selectNode" -> {
                        // arg — hex-id вида !ab12cd34 или короткое имя
                        val num = arg.removePrefix("!").toLongOrNull(16)?.toInt()
                        if (num != null) service?.selectNode(num) else toast("Неверный ID узла: $arg")
                    }
                    "pingNow" -> service?.pingNow()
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
                    else -> toast("Неизвестная команда: $command")
                }
            }
        }
    }
}