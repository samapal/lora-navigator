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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Choreographer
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
import com.example.loranav.core.AutoSwitchFeature
import com.example.loranav.core.NavState
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.maps.MapDownloader
import com.example.loranav.maps.MapsFeature
import com.example.loranav.maps.TileFileServer
import com.example.loranav.maps.TileStore
import com.example.loranav.mesh.MeshtasticBle
import com.example.loranav.mesh.MeshtasticUsb

import com.example.loranav.service.NavigatorService
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "MainActivity"

/**
 * Точка входа: WebView с tma.html + мост [Bridge] ↔ [NavigatorService].
 *
 * UI остаётся веб-прототипом (карта, компас, шкала сигнала); вся тяжёлая
 * работа — BLE/USB, GPS, движок пеленга — в foreground-сервисе.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var service: NavigatorService? = null
    private var bound = false

    /* ── Офлайн-карты (Block 05): изолированный модуль maps ──
       Логика блоков 01–04 не зависит от этих полей. */
    private var tileServer: TileFileServer? = null
    private var osmRetryLastAttemptMs = 0L

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            // Сервис стартуем ТОЛЬКО из этого колбэка: requestRuntimePermissions()
            // раньше вызывал старт сразу и не дожидаясь диалога — FGS без выданного
            // BLUETOOTH_CONNECT ронял приложение на Android 14+ (SecurityException /
            // ForegroundServiceDidNotStartInTimeException).
            //
            // Считаем от ФАКТИЧЕСКИ выданных разрешений (granted()), а не от
            // result: result содержит только те ключи, что были в запросе. Если
            // BT-ключей в result нет (их не запрашивали — уже выданы), пустой
            // filter.all{} даёт «пустую истину» = true, и FGS типа connectedDevice
            // стартовал без BLUETOOTH_CONNECT. То же для локации: «FINE не было в
            // запросе» ≠ «FINE выдан».
            val btOk = PermissionsDecision.btOk(
                granted(Manifest.permission.BLUETOOTH_CONNECT),
                granted(Manifest.permission.BLUETOOTH_SCAN),
            )
            // Для навигации нужен именно ТОЧНЫЙ фикс: COARSE-only уходит в
            // engine.ownCoarse (точность > MAX_OWN_ACCURACY_M) и в одометрию
            // не идёт — по грубому фиксу стрелка прыгает.
            val locOk = PermissionsDecision.locationOkForNavigation(
                granted(Manifest.permission.ACCESS_FINE_LOCATION),
            )
            // COARSE без FINE — «Приблизительное»: не запускаем пеленгование
            // молча, просим включить Precise (настройки приложения).
            warnIfApproximateOnly()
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
                        // A1: БЕЗ %.format — на ru-локали даёт «287,3» →
                        // LN.setNativeHeading(287,3): дробь теряется. Double.toString
                        // всегда с точкой — локаль-безопасно.
                        postToWeb("window.LN&&LN.setNativeHeading($deg)")
                    }
                }
            }
            pushStateNow()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    /**
     * v5.8.2 WP-2: permission отзывается системой при disconnect — replug
     * ВСЕГДА идёт через диалог, поэтому [handleUsbAttachIntent] только
     * запрашивает разрешение, а подключение выполняет ЭТОТ приёмник:
     * grant в диалоге = продолжение ЯВНОГО согласия пользователя
     * (switchToUsb сам проверит порт и живой линк — политику не обходим).
     * Внутреннего приёмника в MeshtasticUsb нет (WP-0.1) — регистрируем здесь.
     */
    private val usbPermissionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action != MeshtasticUsb.ACTION_PERMISSION) return
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                toast("доступ выдан — подключаю USB")
                service?.switchToUsb()
            } else {
                toast("доступ к USB не выдан — нажмите кнопку ещё раз и разрешите")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            android.content.IntentFilter(MeshtasticUsb.ACTION_PERMISSION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        requestRuntimePermissions { startNavigationService() }

        /* Офлайн-карты: сервер тайлов поднимается БЕЗУСЛОВНО, СИНХРОННО
           до загрузки WebView (порт уходит в JS через mapsPort). Аварийный
           флаг MapsFeature гасит только скачивание, не раздачу того,
           что уже скачано. */
        startTileServer()

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.setSupportZoom(false)
        web.settings.builtInZoomControls = false
        web.settings.displayZoomControls = false
        web.settings.useWideViewPort = true
        web.settings.loadWithOverviewMode = true
        if (com.example.loranav.BuildConfig.DEBUG) {
            android.webkit.WebView.setWebContentsDebuggingEnabled(true)
        }
        /* T1.5: страховка к network_security_config.xml — WebView на file://
           не должен резать http://127.0.0.1:<порт>/dem/… как mixed content. */
        web.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        web.setBackgroundColor(0xFF0A0E0A.toInt())
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Фаза 0: JS-диагностика (raf-gap, visibilitychange) включается
                // ТОЛЬКО в debug-сборке (BuildConfig.DEBUG — флаг приложения,
                // не типа сборки ROM).
                if (com.example.loranav.BuildConfig.DEBUG) {
                    view?.evaluateJavascript("window.LN_DEBUG=true", null)
                }
            }
        }
        // Диагностика Ф6: прокинуть console.log/warn/error из WebView в logcat.
        // Без этого JS-ошибки (например, падение loadOfflineArea) невидимы:
        // Logcat приложения на LineageOS глушится, а chromium-консоль не
        // пересылается. ТОЛЬКО в debug-сборке.
        if (com.example.loranav.BuildConfig.DEBUG) {
            web.webChromeClient = object : android.webkit.WebChromeClient() {
                override fun onConsoleMessage(msg: android.webkit.ConsoleMessage): Boolean {
                    android.util.Log.w(
                        "LN.WebConsole",
                        "[${msg.messageLevel()}] ${msg.message()} " +
                            "(${msg.sourceId()}:${msg.lineNumber()})",
                    )
                    return true // не отправлять в системный dev-tools
                }
            }
        }
        web.loadUrl("file:///android_asset/lora-navigator.html")
        setContentView(web)

        handleUsbAttachIntent(intent)
    }

    /**
     * Foreground-сервис: линк и пеленг живут, даже когда экран выключен.
     * Стартуем только ПОСЛЕ runtime-разрешений (из колбэка permissionLauncher):
     * на Android 14+ FGS типа connectedDevice без BLUETOOTH_CONNECT падает с
     * SecurityException, а система ждёт startForeground() ~5 с и роняет
     * приложение (ForegroundServiceDidNotStartInTimeException).
     *
     * Тип FGS выбирается СТРОГО по фактически выданным разрешениям (btOk/locOk
     * считаются через granted(), а не берутся из ответа диалога). Если сервис
     * уже жив в foreground без нужного типа (разрешение выдано ПОСЛЕ старта) —
     * перезапускаем startForeground с полным типом, иначе GPS-подписка на
     * Android 14+ не проходит.
     *
     * @param btOk выданы ли BT-разрешения — иначе тип FGS только location.
     * @param locOk выдана ли ТОЧНАЯ геолокация (FINE): только она даёт GNSS-фиксы.
     */
    private fun startNavigationService(
        btOk: Boolean = granted(Manifest.permission.BLUETOOTH_CONNECT) ||
            granted(Manifest.permission.BLUETOOTH_SCAN),
        locOk: Boolean = granted(Manifest.permission.ACCESS_FINE_LOCATION),
    ) {
        if (PermissionsDecision.canStartForeground(btOk, locOk)) {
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
        // C2: регистрация сенсора — в сервисе; здесь только диагностика кадров.
        frameDiagStart()
        // P3: единственный допустимый триггер — возвращение Activity на экран.
        // Повтор не выполняется при каждом regionsJson()/onRegionList и не чаще
        // одного раза за процесс благодаря one-shot slot в MapDownloader.
        lifecycleScope.launch { schedulePoliteOsmRetryIfNeeded() }
        /* Разрешение на точную геолокацию обычно выдают в системном диалоге /
           настройках, НЕ перезапуская приложение. Без этой проверки сервис
           оставался бы подписан без GPS весь сеанс: здесь переподнимаем
           foreground-тип с location и GPS-подписку в момент возврата. */
        warnIfApproximateOnly()
        if (bound && granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            val intent = Intent(this, NavigatorService::class.java)
            intent.putExtra(
                NavigatorService.EXTRA_FGS_BT,
                granted(Manifest.permission.BLUETOOTH_CONNECT) ||
                    granted(Manifest.permission.BLUETOOTH_SCAN),
            )
            intent.putExtra(NavigatorService.EXTRA_FGS_LOCATION, true)
            ContextCompat.startForegroundService(this, intent)
        }
    }

    override fun onPause() {
        super.onPause()
        frameDiagStop()
    }

    // ── Фаза 0: диагностика просадок кадров main-треда (Choreographer) ─────
    // Под нагрузкой BLE-пакетов main застревает: сенсорные события и rAF
    // WebView тормозят вместе. Логируем раз в 2 с и ТОЛЬКО при skips>10 —
    // сама диагностика не должна шуметь под нагрузкой. Только в debug-сборке.
    private var frameDiagActive = false
    private var frameDiagFrames = 0
    private var frameDiagLastWindowMs = 0L

    private val frameDiagCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameDiagActive) return
            frameDiagFrames++
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Раз в 2 с: сколько кадров не пришло за окно (оценка от 60 Гц). */
    private val frameDiagTicker: Runnable = object : Runnable {
        override fun run() {
            if (!frameDiagActive) return
            val now = android.os.SystemClock.uptimeMillis()
            val windowMs = now - frameDiagLastWindowMs
            val expected = (windowMs / 1000L * 60L).toInt()
            val skips = (expected - frameDiagFrames).coerceAtLeast(0)
            if (skips > 10) {
                Log.w(TAG, "frames: skips=$skips за ${windowMs} мс (main-thread jank)")
            }
            frameDiagFrames = 0
            frameDiagLastWindowMs = now
            Handler(Looper.getMainLooper()).postDelayed(frameDiagTicker, 2_000L)
        }
    }

    private fun frameDiagStart() {
        if (!com.example.loranav.BuildConfig.DEBUG || frameDiagActive) return
        frameDiagActive = true
        frameDiagFrames = 0
        frameDiagLastWindowMs = android.os.SystemClock.uptimeMillis()
        Choreographer.getInstance().postFrameCallback(frameDiagCallback)
        Handler(Looper.getMainLooper()).postDelayed(frameDiagTicker, 2_000L)
    }

    private fun frameDiagStop() {
        frameDiagActive = false
        Choreographer.getInstance().removeFrameCallback(frameDiagCallback)
    }

    override fun onDestroy() {
        /* Офлайн-карты: гасим сервер тайлов. Задачи докачки НЕ отменяем:
           WorkManager-задача живёт в своём процессе и переживает смерть
           Activity (Home/recents/поворот). Отмена — только кнопкой «Отмена»
           (MapDownloader.cancel) и аварийным флагом MapsFeature. */
        runCatching { unregisterReceiver(usbPermissionReceiver) }
        runCatching { tileServer?.stop() }
        tileServer = null
        if (bound) {
            runCatching { unbindService(connection) }
            bound = false
        }
        super.onDestroy()
    }

    /* C2: весь sensor-код (регистрация, onSensorChanged/onAccuracyChanged, расчёт склонения, рейт-лимит) переехал в NavigatorService: курс живёт, пока жив сервис (экран выключен / Activity на паузе — engine.headingDeg продолжает обновляться, scan-бины копятся, сонификация слышна). Здесь остались только коллекторы heading/uiState. */    // ── Наблюдение за состоянием сервиса → WebView ─────────────────────────

    private fun observeService() {
        val svc = service ?: return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.uiState.collectLatest { state ->
                    postToWeb(buildStateJs(state))
                    lifecycleScope.launch { autoDownloadAroundSelf(state) }
                }
            }
        }
    }

    /**
     * Автоскачивание региона вокруг пеленгатора при первом GPS-фиксе.
     *
     * Ключ региона берётся из [TileStore.Region.makeKey] (округление ~100 м),
     * поэтому дрожание ownPos не плодит задачи; дедуп по ключу + проверка
     * готовности на диске → регион ставится в очередь РОВНО ОДИН раз.
     * Размер — [MapDownloader.DEFAULT_SIZE_KM] (9 км, 66 тайлов).
     *
     * Ошибки молча гасятся: автоскачивание — удобство, а не критичный путь;
     * явные кнопки блока 05 работают независимо.
     */
    private var autoDownloadKey: String? = null

    private suspend fun autoDownloadAroundSelf(state: NavigatorService.UiState) = withContext(Dispatchers.IO) {
        if (!MapsFeature.isEnabled(this@MainActivity)) return@withContext
        val fix = state.ownPosFix ?: return@withContext
        val key = runCatching {
            TileStore.Region.makeKey(fix.lat, fix.lon, MapDownloader.DEFAULT_SIZE_KM)
        }.getOrNull() ?: return@withContext
        if (key == autoDownloadKey) return@withContext
        val store = TileStore(this@MainActivity)
        // Уже скачано (или докачивается) — ставить в очередь нечего.
        if (store.region(key)?.ready == true) { autoDownloadKey = key; return@withContext }
        val active = runCatching {
            WorkManager.getInstance(this@MainActivity)
                .getWorkInfosByTagFlow(MapDownloader.regionTag(key))
                .first()
                .any { !it.state.isFinished }
        }.getOrDefault(false)
        if (active) { autoDownloadKey = key; return@withContext }
        autoDownloadKey = key
        runCatching {
            MapDownloader.enqueue(
                this@MainActivity, key, fix.lat, fix.lon, MapDownloader.DEFAULT_SIZE_KM,
            )
            Log.i(TAG, "maps: автоскачивание региона вокруг себя $key")
        }.onFailure {
            // Ключ можно сбросить: при неудаче попробуем на следующем фиксе.
            autoDownloadKey = null
            Log.w(TAG, "maps: автоскачивание не поставлено: ${it.message}")
        }
    }

    private fun pushStateNow() {
        service?.let { postToWeb(buildStateJs(it.uiState.value)) }
    }

    private fun buildStateJs(state: NavigatorService.UiState): String {
        // P2: замер стоимости сборки JSON на main-потоке — полевое лого «frames:
        // skips=38 за 2000 мс» показывало jank main-thread; если buildStateJs
        // (§nodes ~60 узлов) тяжелеет, это видно в logcat.
        val startNs = if (com.example.loranav.BuildConfig.DEBUG) android.os.SystemClock.uptimeMillis() else 0L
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
            put("usbConnected", state.usbConnected)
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
            /* H: диагностика GPS-подписки и счётчик точек журнала ходьбы —
               по полевому тесту «стрелка прыгает» без них было не отличить от
               «фиксов нет вовсе»: обе картины выглядели одинаково. */
            state.gpsDiag.let { if (it.isNotEmpty()) put("gpsDiag", it) }
            put("spatialPoints", state.spatialPoints)
            // B4: хват компаса — переключатель auto/flat/chest, активная ось,
            // |R[8]| и бейдж «переход хвата» в панели 04 (bridge.js).
            put(
                "compass",
                JSONObject().apply {
                    put("grip", state.gripMode)
                    put("flat", state.gripFlat)
                    put("absR8", state.gripAbsR8)
                    put("transition", state.gripTransition)
                }
            )
            if (nav != null) put("nav", navJson(nav))
        }
        // P2: замер стоимости сборки — >50 мс на main-thread это уже вклад в jank.
        if (com.example.loranav.BuildConfig.DEBUG) {
            val elapsedMs = android.os.SystemClock.uptimeMillis() - startNs
            if (elapsedMs > 50) Log.w(TAG, "buildStateJs: ${elapsedMs} мс (main-thread jank)")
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
        /* Block B: быстрый уровень S (медиана 5 пакетов) — ПЕРВИЧНОЕ число
           #dbm: сглаженное живёт минуты и на подходе к цели отстаёт. */
        nav.rssiFastDb?.let { put("rssiFast", it) }
        /* Block C: hot/cold-подсказка (ТЕПЛЕЕ/ХОЛОДНЕЕ/РОВНО + Δ дБ) — баннер
           и цвет трека в bridge.js. */
        nav.hotColdState?.let { put("hotColdState", it) }
        nav.hotColdDeltaDb?.let { put("hotColdDeltaDb", it) }
        /* Block C: лучи RayFix — слой карты «Лучи» (по умолчанию выключен,
           переключатель LN._layerRays в bridge.js). */
        if (nav.rayFixRays.isNotEmpty()) {
            put("rays", JSONArray().apply {
                nav.rayFixRays.forEach { r ->
                    put(JSONObject().apply {
                        put("lat", r.lat)
                        put("lon", r.lon)
                        put("brg", r.bearingDeg)
                        put("conf", r.confidence)
                    })
                }
            })
        }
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
        /* Задача A: потеря связи с маяком — бейдж #linkbadge в bridge.js
           (красный «вернитесь по треку» / жёлтый «маяк молчит»). */
        put("linkWarn", nav.linkWarn)
        put("linkLost", nav.linkLost)
        nav.rssiAgeMs?.let { put("rssiAge", it) }
        /* Explicit arrow mode and GNSS frozen state */
        put("arrowMode", nav.arrowMode)
        put("ownFrozen", nav.ownFrozen)
        /* v5 P3: зонный арбитраж стрелки — режим, удержание и его возраст.
           bridge.js читает их в LN._regime / LN._arrowHold / LN._holdAgeMs:
           по arrowHold UI рисует стрелку янтарной/пунктирной («это память,
           а не измерение»), по holdAgeMs печатает «УДЕРЖАНИЕ Ns». */
        put("regime", nav.regime)
        put("arrowHold", nav.arrowHold)
        put("holdAgeMs", nav.holdAgeMs)
        put("ownFresh", nav.ownFresh)
        /* Задача B: область вероятности маяка (эллипс на карте) и линия
           «куда идти» — рисуется html drawMap() через G(), только нативный писатель. */
        nav.region?.let { r ->
            put(
                "region",
                JSONObject().apply {
                    put("source", r.source)
                    put("lat", r.lat)
                    put("lon", r.lon)
                    put("semiMajor", r.semiMajorM)
                    put("semiMinor", r.semiMinorM)
                    if (r.azimuthDeg.isFinite()) put("azimuth", r.azimuthDeg)
                    put("sigma", r.sigmaM)
                    put("mirror", r.mirror)
                    put("usedPoints", r.usedPoints)
                    r.ageS?.let { put("ageS", it) }
                },
            )
        }
        nav.walkBearingDeg?.let { put("walkBearing", it) }
        nav.walkDistM?.let { put("walkDist", it) }
        /* ARROW_TRACE: последние 10 строк трейса писателя стрелки — для
           полевого UI (долгий тап на компас) без adb. */
        if (nav.arrowTrace.isNotEmpty()) put("arrowTrace", JSONArray(nav.arrowTrace))
        /* Координаты цели RayFix — проброс для карты (проверка задачи B). */
        nav.rayFixLat?.let { put("rayLat", it) }
        nav.rayFixLon?.let { put("rayLon", it) }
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

    /**
     * Запрашивает runtime-разрешения. Геолокация запрашивается ОДНИМ запросом
     * ОБЕИМ permission (FINE + COARSE): на Android 12+ (targetSdk 31+) система
     * показывает диалог «Приблизительное / Точное» только когда запрошены оба;
     * FINE в одиночку трактуется как approximate и точный фикс не выдаётся —
     * полевой провал режима поиска.
     */
    private fun requestRuntimePermissions(onAllGranted: () -> Unit) {
        val needed = mutableListOf<String>()
        // Geolocation: FINE + COARSE парой, если не выдан хотя бы один из них.
        // Запрашиваем оба, даже если один уже выдан: система иначе не предложит
        // точный фикс.
        val fineGranted = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        val coarseGranted = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (PermissionsDecision.neededLocationPair(fineGranted, coarseGranted)) {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
            needed += Manifest.permission.ACCESS_COARSE_LOCATION
        }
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

    /**
     * «Приблизительное» (COARSE выдан, FINE нет): молча пеленговать нельзя —
     * точность ~км уходит в [NavigatorEngine.ownCoarse], одометрия/градиент не
     * копятся, стрелка прыгает. Показываем постоянный баннер с кнопкой настроек,
     * где включается «Точное местоположение». Навигация по грубому фиксу НЕ
     * запускается: тип FGS остаётся connectedDevice, GPS-подписка в сервисе
     * гейтится FINE.
     */
    private fun warnIfApproximateOnly() {
        val coarseOnly = PermissionsDecision.isApproximateOnly(
            granted(Manifest.permission.ACCESS_FINE_LOCATION),
            granted(Manifest.permission.ACCESS_COARSE_LOCATION),
        )
        if (!coarseOnly) {
            preciseBanner?.let { b -> runOnUiThread { b.visibility = android.view.View.GONE } }
            return
        }
        Log.w(TAG, "perm: только COARSE — точный фикс недоступен, показываем баннер «Precise»")
        runOnUiThread { showPreciseBanner() }
    }

    /** Постоянный баннер «нужно ТОЧНОЕ местоположение» + кнопка настроек. */
    private var preciseBanner: android.widget.TextView? = null

    private fun showPreciseBanner() {
        if (preciseBanner != null) return
        val banner = android.widget.TextView(this).apply {
            text = "ДЛЯ ПОИСКА НУЖНО ТОЧНОЕ МЕСТОПОЛОЖЕНИЕ: разрешён только приблизительный фикс — " +
                "стрелка будет прыгать и точки не накопятся. Нажмите, чтобы включить «Точное» →"
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF8A1F1F.toInt())
            setPadding(24, 24, 24, 24)
            isClickable = true
            setOnClickListener {
                runCatching {
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", packageName, null),
                        ),
                    )
                }.onFailure { toast("Откройте настройки приложения вручную") }
            }
        }
        (web.parent as? android.view.ViewGroup)?.addView(
            banner,
            android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        preciseBanner = banner
    }

    // ── USB: подключение пеленгатора по cable ──────────────────────────────

    private fun handleUsbAttachIntent(intent: Intent?) {
        val device: android.hardware.usb.UsbDevice =
            intent?.getParcelableExtra(UsbManager.EXTRA_DEVICE) ?: return
        val um = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return
        val svc = service
        if (svc != null) {
            // U1: при живом сервисе attach обрабатывает сервис
            // (usbAttachReceiver + дебаунс закрывают дубли с этим интент-путем).
            svc.handleUsbAttach(device)
            postToWeb("window.LN&&LN.onUsbAttached&&LN.onUsbAttached()")
            return
        }
        // U5: cold-start fallback — сервис ещё не привязан.
        if (um.hasPermission(device)) {
            // Permission уже есть: ничего не делаем, checkUsbPresenceOnStartup
            // в onCreate сервиса подхватит сам.
            postToWeb("window.LN&&LN.onUsbAttached&&LN.onUsbAttached()")
            return
        }
        if (!AutoSwitchFeature.isEnabled(this)) {
            toast("USB-пеленгатор подключён — нажмите «Heltec (USB)» для связи")
            return
        }
        val granted = MeshtasticUsb(this).requestPermission(device)
        if (!granted) toast("разрешите доступ в диалоге — подключение выполнится автоматически")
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
            // Диагностика (MIUI режет D/V): команда от WebView + привязка сервиса.
            // service==null больше не тихий no-op — пользователь видит toast.
            Log.w(TAG, "cmd('$command','$arg') service=${service != null}")
            if (service == null) {
                runOnUiThread { toast("Сервис не подключён") }
            }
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
                    // v5.8.1 S1: рабочие кнопки переключения транспорта (арг USB/BLE).
                    "switchTransport" -> when (arg) {
                        "USB" -> service?.switchToUsb()
                        "BLE" -> service?.switchToBle()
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
                    // «ПОИСК БЕЗ КООРДИНАТ»: arg = "1"/"0"/"" (toggle).
                    // C3: через сервис — мутация engine.blindMode на engine-thread.
                    "blindToggle" -> service?.toggleBlindMode(arg)
                    "calibrate" -> {
                        // arg = "rssi1m,n"
                        val parts = arg.split(",")
                        if (parts.size == 2) {
                            val r1 = parts[0].toDoubleOrNull()
                            val n = parts[1].toDoubleOrNull()
                            if (r1 != null && n != null) service?.setCalibration(r1, n)
                        }
                    }
                    /* B2: grip override removed — operator only uses horizontal grip (+Y).
                       No-op: show toast confirming fixed grip. */
                    "grip" -> toast("Хват зафиксирован: горизонтальный (+Y)")
                    // Мастер полевой калибровки: arg = "distM,rssi" —
                    // замер на точке; после ≥2 точек МНК даёт (rssi1m, n, σ).
                    // C3: fire-and-forget — результат покажет toast() из сервиса.
                    "calibratePoint" -> {
                        val parts = arg.split(",")
                        val d = parts.getOrNull(0)?.toDoubleOrNull()
                        val r = parts.getOrNull(1)?.toDoubleOrNull()
                        val svc = service
                        if (d != null && r != null && svc != null) {
                            svc.calibratePoint(d, r)
                        }
                    }
                    /* T3.3: однотап-калибровка «Я в 10 м от маяка, лицом к нему».
                       arg пустой — начать сбор; "0"/"cancel" — отменить.
                       C3: fire-and-forget — результат через toast() из сервиса. */
                    "oneTapCalibrate" -> {
                        val svc = service
                        if (svc != null) {
                            if (arg == "0" || arg == "cancel") {
                                svc.cancelOneTapCalibration()
                            } else {
                                svc.beginOneTapCalibration()
                            }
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
                    /* Explicit arrow mode selector */
                    "arrowMode" -> {
                        val svc = service
                        if (svc != null) {
                            val mode = when (arg.uppercase()) {
                                "HOT_COLD" -> NavigatorEngine.ArrowMode.HOT_COLD
                                "SCAN_360" -> NavigatorEngine.ArrowMode.SCAN_360
                                "AUTO" -> NavigatorEngine.ArrowMode.AUTO
                                else -> NavigatorEngine.ArrowMode.HOT_COLD
                            }
                            svc.setArrowMode(mode)
                            toast("Режим стрелки: $arg")
                        }
                    }
                    /* ── Офлайн-карты (Block 05): изолированные команды моста ──
                       Блоки 01–04 этих веток не касаются. */
                    "mapsPort" -> postToWeb("LN.maps.setPort(${tileServer?.localPort ?: 0})")
                    "downloadRegion" -> lifecycleScope.launch { downloadRegion(arg) }
                    "regionList" -> lifecycleScope.launch { val json = regionsJson(); postToWeb("LN.maps.onRegionList($json)") }
                    /* T1.6: отмена докачки выбранного региона (кнопка «Отмена»). */
                    "regionCancel" -> lifecycleScope.launch {
                        withContext(Dispatchers.IO) { MapDownloader.cancel(this@MainActivity, arg) }
                        postToWeb("LN.maps.onDownloadError('СКАЧИВАНИЕ ОТМЕНЕНО')")
                        val json = regionsJson()
                        postToWeb("LN.maps.onRegionList($json)")
                    }
                    "regionDelete" -> lifecycleScope.launch {
                        withContext(Dispatchers.IO) { TileStore(this@MainActivity).deleteRegion(arg) }
                        val json = regionsJson()
                        postToWeb("LN.maps.onRegionList($json)")
                    }
                    else -> toast("Неизвестная команда: $command")
                }
            }
        }
    }

    // ── Офлайн-карты (Block 05): изолированные хелперы ──────────────────────────────

    /**
     * Старт TileFileServer (до загрузки WebView). Сервер работает ВСЕГДА:
     * аварийный флаг MapsFeature гасит только постановку задач докачки
     * (MapDownloader.doWork), но не раздачу уже скачанных регионов.
     * T1.1: MapDownloader.init() больше НЕ здесь — вызывается из
     * NavApp.onCreate() (Application-контекст, без гонки с WorkManager).
     */
    private fun startTileServer() {
        val logFile = java.io.File(cacheDir, "server_debug.log")
        runCatching {
            val server = TileFileServer(TileStore(this))
            server.start()
            tileServer = server
            Log.i(TAG, "maps: сервер тайлов на порту ${server.localPort}")
            runCatching { logFile.writeText("port=${server.localPort}\n") }
        }.onFailure {
            Log.w(TAG, "maps: сервер не запущен: ${it.message}")
            runCatching { logFile.appendText("FAILED: ${it.message}\n") }
        }
        // T1.4: единая подписка на ВСЕ задачи докачки (по общему тегу).
        observeMapsWork()
    }

    /**
     * Скачивание региона: arg = "lat,lon,sizeKm" (дефолт — Новочеркасск 9×9 км).
     * T1.6: размер 3/9/15 км приходит из селектора блока 05; предохранитель
     * MAX_TILES внутри MapDownloader отклонит слишком большой bbox с
     * понятным сообщением в #mprog (а не молчаливым «ГОТОВ ✓»):
     * «регион слишком большой — уменьшите размер».
     * Аварийный флаг MapsFeature (только отладка через run-as) гаситenqueue.
     */
    private suspend fun downloadRegion(arg: String) {
        if (!MapsFeature.isEnabled(this)) {
            toast("Офлайн-карты выключены (аварийный флаг)")
            return
        }
        val parts = arg.split(",")
        val lat = parts.getOrNull(0)?.toDoubleOrNull() ?: MapDownloader.DEFAULT_LAT
        val lon = parts.getOrNull(1)?.toDoubleOrNull() ?: MapDownloader.DEFAULT_LON
        val size = parts.getOrNull(2)?.toDoubleOrNull() ?: MapDownloader.DEFAULT_SIZE_KM
        val key = TileStore.Region.makeKey(lat, lon, size)
        withContext(Dispatchers.IO) {
            MapDownloader.enqueue(this@MainActivity, key, lat, lon, size)
        }
        /* R3: регион виден в списке СРАЗУ — «<key> · N×N км · загрузка… 0%».
           До завершения задачи список не слался, поэтому докачка была невидима
           (C2: нечего выбирать, нечего отменять). */
        val json = regionsJson()
        postToWeb("LN.maps.onRegionList($json)")
        toast("Скачивание региона $key запущено")
    }

    /**
     * Список регионов для JS (команда regionList): готовые И качающиеся
     * (staging `<key>.tmp` — иначе нечего отменять кнопкой «Отмена»).
     * C1: у каждого региона — рекурсивный размер каталога в байтах
     * (считаем в Kotlin, не через TileFileServer); JS показывает
     * «<key> · 9×9 км · ✓» и «Занято: <сумма> МБ».
     */
    private suspend fun regionsJson(): String = withContext(Dispatchers.IO) {
        val store = TileStore(this@MainActivity)
        // P3: повтор принадлежит списку регионов, а не его сериализации для JS.
        // Намеренно не вызываем side-effecting enqueue из тела формирования JSON,
        // чтобы каждый путь к onRegionList не мог поставить повторную работу.
        val regions = store.listRegions()
        val arr = JSONArray()
        var totalBytes = 0L
        regions.forEach { r ->
            val bytes = store.dirSizeBytes(r.key)
            totalBytes += bytes
            arr.put(JSONObject().apply {
                put("key", r.key)
                put("lat0", r.lat0)
                put("lon0", r.lon0)
                put("sizeKm", r.sizeKm)
                put("ready", r.ready)
                // Фаза 2: osm.json есть — карта отрисуется с подложкой
                put("hasOsm", r.hasOsm)
                // Open-Meteo DEM: dem_grid.bin есть — карта отрисуется с рельефом
                put("hasDem", r.hasDem)
                // DEM ЛЮБОГО типа (dem_grid.bin ИЛИ Terrarium PNG) — бейдж
                // «реальность» в списке регионов.
                put("hasDemAny", r.hasDemAny)
                // E2: топотайлы есть — JS рисует их как подложку (с атрибуцией)
                put("hasTopo", store.hasTopo(r.key))
                // C1: размер региона на диске
                put("sizeBytes", bytes)
            })
        }
        // Качающиеся регионы (активные задачи WorkManager): «загрузка… N%»
        // в JS — иначе нечего отменять кнопкой «Отмена» (C2).
        activeDownloads().forEach { w ->
            totalBytes += store.dirSizeBytes("${w.key}.tmp")
            arr.put(JSONObject().apply {
                put("key", w.key)
                put("lat0", w.lat0)
                put("lon0", w.lon0)
                put("sizeKm", w.sizeKm)
                put("ready", false)
                put("hasOsm", false)
                put("hasDem", false)
                put("hasDemAny", false)
                put("hasTopo", false)
                put("sizeBytes", store.dirSizeBytes("${w.key}.tmp"))
                put("downloading", true)
                put("pct", w.pct)
            })
        }
        // Итоговая строка «Занято: … МБ» (C1) — отдельным полем.
        JSONObject().apply {
            put("totalBytes", totalBytes)
            put("regions", arr)
        }.toString()
    }

    /**
     * P3: один вежливый повтор OSM на регион за время жизни процесса.
     *
     * Повтор намеренно отправляется через обычный MapDownloader work с
     * EXTRA_OSM_RETRY: сохраняется существующий путь cancelAllWorkByTag +
     * REPLACE и наблюдатель прогресса. Если Overpass снова недоступен, готовый
     * регион остаётся валидным, а P2-бейдж показывает отсутствие OSM.
     */
    /**
     * P3 запускается от жизненного цикла Activity, а не от сериализации
     * regionsJson(). Отложенный вызов не блокирует первый ответ списка и не
     * открывает второй слот: one-shot защита находится внутри MapDownloader.
     */
    private suspend fun schedulePoliteOsmRetryIfNeeded() = withContext(Dispatchers.IO) {
        val store = TileStore(this@MainActivity)
        val candidates = store.listRegions().filter {
            MapDownloader.shouldRetryMissingOsm(
                ready = it.ready,
                hasDem = it.hasDemAny,
                hasOsm = it.hasOsm,
                /* PHYS-фикс 24.12: регион с osm.json, но без osm_index.json —
                   тоже кандидат (P3 достроит индекс, улицы/домы вернутся). */
                hasOsmIndex = it.hasOsmIndex,
                hasTopo = store.hasTopo(it.key),
            )
        }
        if (candidates.isEmpty()) return@withContext
        val candidate = candidates.firstOrNull { region ->
            val activeTask = runCatching {
                WorkManager.getInstance(this@MainActivity)
                    .getWorkInfosByTagFlow(MapDownloader.regionTag(region.key))
                    .first()
                    .any { !it.state.isFinished }
            }.getOrDefault(false)
            !activeTask
        } ?: return@withContext
        val allowedAt = MapDownloader.tryClaimOsmRetry(osmRetryLastAttemptMs)
        if (allowedAt < 0L) return@withContext
        osmRetryLastAttemptMs = allowedAt
        runCatching {
            MapDownloader.enqueueOsmRetry(
                this@MainActivity,
                candidate.key,
                candidate.lat0,
                candidate.lon0,
                candidate.sizeKm,
            )
            Log.i(TAG, "maps: P3 единичный вежливый повтор OSM для ${candidate.key}")
        }.onFailure {
            Log.w(TAG, "maps: P3 повтор OSM не поставлен: ${it.message}")
        }
    }

    /** Активная задача докачки одного региона (для списка «загрузка… N%»). */
    private data class ActiveDownload(
        val key: String,
        val lat0: Double,
        val lon0: Double,
        val sizeKm: Double,
        val pct: Int,
    )

    /**
     * Незавершённые задачи докачки из WorkManager (тег [MapDownloader.TAG_PUBLIC]).
     * Ключ/координаты/размер — из InputData задачи, pct — из прогресса.
     */
    private suspend fun activeDownloads(): List<ActiveDownload> = withContext(Dispatchers.IO) {
        val out = mutableListOf<ActiveDownload>()
        val infos = runCatching {
            WorkManager.getInstance(this@MainActivity)
                .getWorkInfosByTagFlow(MapDownloader.TAG_PUBLIC)
                .first()
        }.getOrDefault(emptyList())
        infos.filter { !it.state.isFinished }.forEach { info ->
            // Ключ региона — из тега задачи (MapDownloader.regionTag); InputData
            // из WorkInfo публично не отдаётся.
            val key = info.tags
                .firstOrNull { it.startsWith(MapDownloader.REGION_TAG_PREFIX) }
                ?.removePrefix(MapDownloader.REGION_TAG_PREFIX)
                ?: return@forEach
            // N5: lat/lon/sizeKm парсятся через Region.normalizeKey — тот же
            // нормализованный ключ, по которому регион находится в хранилище
            // (старые «запятные» ключи T1.2 не ломают список).
            val norm = TileStore.Region.normalizeKey(key)
            val parts = norm.split("_")
            val lat = parts.getOrNull(0)?.toDoubleOrNull() ?: 0.0
            val lon = parts.getOrNull(1)?.toDoubleOrNull() ?: 0.0
            val size = parts.getOrNull(2)?.toDoubleOrNull() ?: 0.0
            out.add(
                ActiveDownload(
                    key = key,
                    lat0 = lat,
                    lon0 = lon,
                    sizeKm = size,
                    pct = info.progress.getInt("pct", 0),
                ),
            )
        }
        out
    }

    /**
     * T1.4: прогресс докачки ЛЮБОГО региона.
     *
     * Было: getWorkInfosForUniqueWorkFlow(name дефолтного региона) + флаг
     * mapsWorkObserved — прогресс работал только для Новочеркасска, а
     * повторный вызов ничего не подписывал.
     * Стало: getWorkInfosByTagFlow по общему тегу задач докачки
     * (MapDownloader.addTag(TAG) при enqueue) — работает для ЛЮБОГО региона
     * и для повторных постановок. Дедупликация — по сигнатуре
     * (id|state|pct|error): одно и то же обновление не уходит в JS дважды.
     */
    private var mapsWorkObserved = false

    /**
     * R3/2.4: последнее отправленное СОСТОЯНИЕ каждой задачи (id → state).
     * Нужен separate map, а не одна переменная: при двух докачивающихся
     * регионах один общий sig чередуется между задачами, и observer
     * пересылал onRegionList на каждый апдейт (зацикленный regionList
     * каждые ~2 с в logcat).
     */
    private val lastStateById = mutableMapOf<UUID, WorkInfo.State>()

    /** Сигнатура последнего отправленного ПРОГРЕССА (дедуп pct-апдейтов). */
    private val lastProgressSigById = mutableMapOf<UUID, String>()

    private fun observeMapsWork() {
        if (mapsWorkObserved) return
        mapsWorkObserved = true
        val wmLog = java.io.File(cacheDir, "wm_debug.log")
        wmLog.writeText("=== observeMapsWork started ===\n")
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WorkManager.getInstance(this@MainActivity)
                    .getWorkInfosByTagFlow(MapDownloader.TAG_PUBLIC)
                    .collectLatest { infos ->
                        runCatching { wmLog.appendText("infos.size=${infos.size}\n") }
                        infos.forEach { info ->
                            val p = info.progress
                            val err = p.getString("error") ?: ""
                            runCatching {
                                wmLog.appendText("  id=${info.id} state=${info.state} pct=${p.getInt("pct", 0)} ok=${p.getInt("ok", 0)} fail=${p.getInt("fail", 0)} err='$err'\n")
                            }
                            /* R5b (D5-фикс): ключ региона задачи — из снимка
                               прогресса (publish/publishError кладут key).
                               UI печатает «регион <key>: …» и не перекрывает
                               статус готового региона ошибкой ДРУГОЙ задачи. */
                            val taskKey = p.getString("key")
                            val sig = "${info.id}|${info.state}|${p.getInt("pct", 0)}|$err"
                            if (lastProgressSigById[info.id] == sig) return@forEach
                            lastProgressSigById[info.id] = sig
                            val progressJson = JSONObject().apply {
                                put("pct", p.getInt("pct", 0))
                                put("ok", p.getInt("ok", 0))
                                put("ok404", p.getInt("ok404", 0))
                                put("fail", p.getInt("fail", 0))
                                put("error", err)
                                put("state", info.state.name)
                                taskKey?.let { put("key", it) }
                            }
                            postToWeb("LN.onDownloadProgress($progressJson)")
                            /* R3/2.4: список регионов обновляется при СМЕНЕ
                               СОСТОЯНИЯ задачи (ENQUEUED/RUNNING/SUCCEEDED/
                               FAILED/CANCELLED), а не на каждый pct — иначе
                               regionsJson() (рекурсивный обход каталогов) шёл бы
                               на каждый процент прогресса. */
                            if (lastStateById[info.id] != info.state) {
                                lastStateById[info.id] = info.state
                                val json = regionsJson()
                                postToWeb("LN.maps.onRegionList($json)")
                            }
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
     *  3) имя узла (короткое/длинное) из node-db пеленгатора;
     *  4) raw hex без префикса, только если по имени ничего не найдено.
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
            return
        }
        // 4) fallback: raw hex без префикса «!» — только если именем не нашли.
        val byRawHex = arg.toLongOrNull(radix = 16)
        if (byRawHex != null) {
            Log.d(TAG, "✅ Parsed raw hex '$arg' -> $byRawHex (0x${byRawHex.toString(16).uppercase()})")
            svc.selectNode(byRawHex)
            return
        }
        Log.w(TAG, "❌ Node not found: '$arg'")
        toast("Узел «$arg» не найден — нажмите ИСКАТЬ и выберите из списка")
    }

    companion object {
        /** Минимальный интервал отправки азимута в WebView (≈15 Гц). */
        private const val HEADING_MIN_INTERVAL_MS = 66L

        /** Рейт-лимит строки лога компаса (шаг 0 диагностики), мс. */
        private const val COMPASS_LOG_INTERVAL_MS = 2_000L

        /** Фаза 0: зазор событий сенсора дольше — лог «compass-gap», мс. */
        private const val COMPASS_GAP_LOG_MS = 500L
    }
}