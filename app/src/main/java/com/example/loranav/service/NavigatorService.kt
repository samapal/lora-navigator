package com.example.loranav.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.loranav.core.MeshNode
import com.example.loranav.core.NavState
import com.example.loranav.core.OwnFix
import com.example.loranav.mesh.BleCandidate
import com.example.loranav.mesh.LinkManager
import com.example.loranav.mesh.MeshtasticBle
import com.example.loranav.mesh.MeshtasticUsb
import com.example.loranav.mesh.RadioTransports
import com.example.loranav.core.AzimuthEstimator
import com.example.loranav.core.Geo
import com.example.loranav.core.NavigatorEngine
import com.example.loranav.core.SessionLog
import com.example.loranav.core.Sonifier
import com.example.loranav.core.SpatialLocator
import com.example.loranav.core.UsbCandidate
import com.example.loranav.core.AutoSwitchFeature
import com.example.loranav.core.isUsbAttachDebounced
import com.example.loranav.core.isUsbLockStale
import com.example.loranav.core.pickStartupUsb
import com.example.loranav.core.wasUsbSession
import com.example.loranav.core.TransportPolicy
import java.io.File
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "NavigatorService"

/**
 * Foreground-сервис: держит radio-линк (BLE/USB), GPS и движок пеленга,
 * пока экран телефона выключен (Android 14+: тип connectedDevice|location обязателен).
 */
class NavigatorService : Service() {

    /* C1: выделенный engine-thread. ВСЕ мутации NavigatorEngine (не
       потокобезопасен), сенсорные события, тикер и BLE-парсинг живут на ОДНОМ
       потоке: под нагрузкой пакетов main-тред больше не застревает — сенсоры
       и rAF WebView не тормозят вместе с движком (корень «залипания компаса
       во время поиска»).
       Таблица часов: sensor event.timestamp — МONOТОННОЕ время (B4);
       wall-clock остаётся у scanOnHeading/SessionLog/watchdog'ов. */
    private val engineThread = android.os.HandlerThread("nav-engine").apply { start() }
    private val engineHandler = android.os.Handler(engineThread.looper)
    private val engineDispatcher = engineHandler.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + engineDispatcher)

    /* T1.6: файл сессии — не потокобезопасен. Все open/write/close/rotate
       операций logFile/logBytes выполняются ИМЕННО на этом одном IO-потоке.
       limitedParallelism(1) не блокирует engine-thread и не сериализует
       остальные IO-задачи приложения. */
    private val logDispatcher = Dispatchers.IO.limitedParallelism(1)

    val link = LinkManager(scope)
    val engine = NavigatorEngine()
    private val ble = MeshtasticBle()
    private lateinit var usb: MeshtasticUsb

    /**
     * BLE-линк до станции-пеленгатора: типизированный статус для UI
     * (подсветка кнопки BLE и строка «Подключен к …» под панелью 03).
     *
     * @property connected линк установлен (Status.Connected с меткой «BLE …»).
     * @property label адрес станции («AA:BB:CC:DD:EE:FF»).
     * @property synced узел синхронизирован с mesh: пришёл ownNode из node-db
     *   (handshake SDK прошёл, база узлов получена). Если ownNode ещё не пришёл
     *   — BLE есть, а синхронизации с Meshtastic нет: UI это показывает.
     */
    data class BleConn(
        val connected: Boolean = false,
        val label: String? = null,
        val synced: Boolean = false,
    )

    /**
     * @property ownPosFix координаты телефона (GPS/A-GPS фикс) — «моя позиция»
     *   для поиска маяка. Позиция mesh-узлов сюда намеренно НЕ подмешивается.
     * @property nodes узлы, которые сейчас онлайн (фильтр как в приложении Meshtastic).
     * @property nodesTotal сколько узлов всего в node-db пеленгатора — для
     *   счётчика «онлайн N из M» в шапке списка.
     */
    data class UiState(
        val connection: String = "нет связи",
        val nav: NavState? = null,
        val nodes: List<MeshNode> = emptyList(),
        val nodesTotal: Int = 0,
        /** Имя собственного узла пеленгатора (в приложении Meshtastic это тоже online-нода). */
        val ownNodeName: String? = null,
        val heading: Double? = null,
        val selected: Long? = null,
        val ownPosFix: OwnFix? = null,
        val ble: BleConn = BleConn(),
        /** Physically connected USB transport, independent of BLE link state. */
        val usbConnected: Boolean = false,
        /**
         * H: диагностика GPS-подписки («нет разрешения» / «подписка ok, фиксов нет» /
         * «геолокация выключена»). По полевому тесту без неё провал GNSS был
         * невидим: стрелка прыгала, а причины в UI не было.
         */
        val gpsDiag: String = "",
        /**
         * H: число точек журнала ходьбы ([com.example.loranav.core.SpatialLog]):
         * гейт SpatialLocator — ≥20 точек при базе ≥50 м. Счётчик сразу показывает,
         * копятся ли точки для вычисления направления маяка.
         */
        val spatialPoints: Int = 0,
        /**
         * B4: хват компаса для UI — режим выбора оси ("auto"/"flat"/"chest"),
         * активная ось (true = плоский +Y, false = «у груди» −Z), |R[8]| (косинус
         * наклона: ≈0 — телефон вертикален, «уехал» из хвата) и признак перехода
         * (смена оси < GRIP_TRANSITION_MS назад): на переходе азимут скачет на
         * 90–180° — UI показывает бейдж вместо «сумасшедшей» стрелки.
         */
        val gripMode: String = "auto",
        val gripFlat: Boolean = true,
        val gripAbsR8: Float = 0f,
        val gripTransition: Boolean = false,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /**
     * T1.6: JSONL-логгер сессии (сборка строк — SessionLog в core; файловая
     * часть ниже: файлы filesDir/logs/session-<ts>.jsonl, ротация 5 МБ × 3,
     * буферизованно на Dispatchers.IO; пишется и при выключенном экране).
     */
    private val sessionLog = SessionLog()
    /** Active BLE/USB transport for packet and event telemetry. */
    private var sessionTransport: String? = null

    /**
     * v5.8 ч.2: политика взаимного исключения транспортов.
     * manualLock — выбранный оператором транспорт; hardLock — подтверждён
     * факт связи (link.ownNode != null); usbRetryCount — подряд неудачи
     * retry того же транспорта (лимит TransportPolicy.MAX_RETRY_SAME).
     */
    private var manualLock: TransportPolicy.Transport? = null
    private var hardLock: Boolean = false
    private var usbRetryCount: Int = 0
    /** v5.8.1 S3: тело retrySameTransport — отменяется при detach. */
    private var usbRetryJob: Job? = null

    /** v5.8.1 2.6: атомарный switch выполняется — retry/автоподключение не лезут. */
    private var switchInProgress = false

    /**
     * USB-кабель воткнут (фоновая доставка, когда Activity не в фокусе).
     * Intent-filter в манифесте MainActivity остаётся для холодного старта
     * (U1): дубли закрывает дебаунс в [handleUsbAttach].
     */
    private val usbAttachReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<android.hardware.usb.UsbDevice>(
                UsbManager.EXTRA_DEVICE,
            ) ?: return
            handleUsbAttach(device)
        }
    }

    /** v5.8.1 S3: detach USB-кабеля → авто-возврат на BLE (регистрация в onCreate). */
    private val usbDetachReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<android.hardware.usb.UsbDevice>(
                UsbManager.EXTRA_DEVICE,
            ) ?: return
            handleUsbDetach(device.deviceName, "detached")
        }
    }

    /**
     * Азимут: лёгкий поток на 10–20 Гц (стрелка компаса не дёргается), отдельно
     * от тяжёлого onState с JSON узлов, который идёт раз в секунду.
     */
    private val _heading = MutableSharedFlow<Double>(extraBufferCapacity = 8)
    val heading: SharedFlow<Double> = _heading.asSharedFlow()

    private var tickerJob: Job? = null
    private var locationManager: LocationManager? = null
    private var gpsListener: LocationListener? = null
    private var autoConnectJob: Job? = null
    /** Пользователь отключился вручную — автоподключение не навязываем. */
    private var autoConnectStopped = false

    /* ── T3.3.3: сонификация + wake-lock ─────────────────────────────────────
       ТЗ: «экран на груди не виден на ходу» — тон/вибро основной канал.
       По умолчанию ВКЛЮЧЕНО (приоритет повышен), выключается кнопкой
       «ЗВУК ВКЛ» через Bridge.cmd("sonifierToggle"). */
    private var sonifierEnabled = true

    /**
     * Wake-lock сессии: PARTIAL_WAKE_LOCK, экран НЕ держим.
     * Почему не FLAG_KEEP_SCREEN_ON: на груди экран всё равно не виден,
     * а разряжать его всю сессию — вред; PARTIAL_WAKE_LOCK держит CPU
     * (radio-поток + тикер + звук) при выключенном экране — на агрессивных
     * прошивках foreground-сервис сам по себе этого не гарантирует.
     * Разрешение WAKE_LOCK уже объявлено в AndroidManifest.xml.
     */
    private var sessionWakeLock: PowerManager.WakeLock? = null

    /**
     * ToneGenerator: STREAM_NOTIFICATION (медиа-поток на бегу обычно заглушен
     * медиа-ручкой/DND, а уведомительный слышно), громкость на полную —
     * улица/ветер. Тип тона задаётся при playTone (см. ниже).
     */
    private val toneGen: ToneGenerator? = runCatching {
        ToneGenerator(AudioManager.STREAM_NOTIFICATION, TONE_VOLUME_PERCENT)
    }.getOrNull()

    /** Вибро: API 31+ — VibratorManager, иначе контекст как Vibrator. */
    @Suppress("DEPRECATION")
    private val vibrator: Vibrator? = runCatching { getSystemService(Vibrator::class.java) }.getOrNull()

    /** Идентификатор последнего проигранного состояния — смена требует перезапуска паттерна. */
    private var lastPlayedState: String? = null

    /**
     * Задача A: предыдущее состояние linkLost — для ОДНОКРАТНОГО двойного
     * гудка+вибро на ВХОД в потерю связи и события link-lost в SessionLog.
     */
    private var prevLinkLost = false

    /** Момент последнего «подхода» паттерна, мс (тик 1 Гц — интервалы кратны 1 с). */
    private var lastPlayMs = 0L

    /**
     * Позиция паттерна внутри серии repeats (0..): каждый repeat играем одним
     * тиковым отрезком (~1 с: durationMs гудка + пауза) — интервалы в
     * core/Sonifier подобраны кратными 1 с, точность тикера достаточна.
     */
    private var patternStep = 0

    /** Включена ли сонификация (для UI-кнопки). */
    val sonifierOn: Boolean get() = sonifierEnabled

    /**
     * T3.3.3 «выключение кнопкой»: переключатель сонификации
     * (кнопка «ЗВУК ВКЛ/ВЫКЛ» в bridge.js → Bridge.cmd("sonifierToggle")).
     * @return актуальное состояние после переключения.
     */
    fun toggleSonifier(): Boolean {
        sonifierEnabled = !sonifierEnabled
        if (!sonifierEnabled) {
            // Выключили посреди серии — сброс и приглушить текущий гудок.
            lastPlayedState = null
            patternStep = 0
            runCatching { toneGen?.stopTone() }
            vibrator?.cancel()
        }
        return sonifierEnabled
    }

    /** Явная установка состояния сонификации (cmd-аргументы "1"/"0"). */
    fun setSonifier(on: Boolean) {
        if (on != sonifierEnabled) toggleSonifier()
    }

    /** Колбэки для UI: список BLE-станций в эфире и найденные USB-порты. */
    var onBleResults: ((List<BleCandidate>) -> Unit)? = null
    var onUsbPorts: ((List<String>) -> Unit)? = null

    inner class NavBinder : Binder() {
        val service: NavigatorService get() = this@NavigatorService
    }

    override fun onBind(intent: Intent?): IBinder = NavBinder()

    override fun onCreate() {
        super.onCreate()
        usb = MeshtasticUsb(this)
        startSessionLog()
        armArrowTraceSink()
        createChannel()
        wireFlows()
        startTicker()
        startGps()
        scope.launch {
            checkUsbPresenceOnStartup()
            autoConnectBonded()
        }
        /* v5.8.1 S3: выдёргивание кабеля → снятие USB-локов и возврат на BLE. */
        ContextCompat.registerReceiver(
            this,
            usbDetachReceiver,
            android.content.IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        /* Авто-подключение на USB при физическом подключении кабеля (U1). */
        ContextCompat.registerReceiver(
            this,
            usbAttachReceiver,
            android.content.IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        /* T3.3.3: wake-lock на сессию: PARTIAL_WAKE_LOCK (экран НЕ держим —
           телефон на груди, экран не виден; держим только CPU, чтобы
           сонификация и radio-поток продолжали работать при выключенном
           экране). Release — в onDestroy(). */
        runCatching {
            sessionWakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lora-navigator::session")
                .apply { acquire() }
        }.onFailure { Log.w(TAG, "T3.3.3: wake-lock не взят: ${it.message}") }
        // C2: компас живёт В СЕРВИСЕ — курс не умирает при паузе Activity /
        // выключенном экране, хотя сервис (FGS) жив: engine.headingDeg
        // продолжает обновляться, бины скана копятся, сонификация слышна.
        startCompass()
        // Сервис стартует в foreground из MainActivity ПОСЛЕ runtime-разрешений
        // (иначе на Android 14+ SecurityException при типе connectedDevice).
    }

    /**
     * v5.8.2: BT-адаптер включён? Через BluetoothManager (getDefaultAdapter
     * deprecated). Выключенное радио — честная диагностика вместо лживого
     * «узел не вещает / другая сборка».
     */
    private fun btAdapterEnabled(): Boolean =
        (getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled) == true

    /** Enum USB-устройств приложения в чистые [UsbCandidate] (S2/S3 pre-flight). */
    private fun currentUsbCandidates(): List<UsbCandidate> =
        usb.allUsbDevices().map { device ->
            val interfaces = (0 until device.interfaceCount).map { index ->
                val usbInterface = device.getInterface(index)
                usbInterface.interfaceClass to usbInterface.interfaceSubclass
            }
            UsbCandidate(device.deviceName, device.vendorId, interfaces)
        }

    /**
     * U3: это наш Meshtastic-кабель? Оба источника: `pickStartupUsb`
     * (VID 9114/12346 + CDC/ACM) ИЛИ `usb.listPorts()` (CP210x/CH340/FTDI
     * через `isLikelyMeshtastic`). Только `pickStartupUsb` отбрасывал бы
     * CP210x/FTDI кабели.
     */
    private fun isKnownMeshtasticAttach(): Boolean =
        pickStartupUsb(currentUsbCandidates()) != null || usb.listPorts().isNotEmpty()

    /** Дебаунс ATTACH по deviceName (U1): один attach — intent-filter + receiver. */
    private val lastUsbAttachByDevice = HashMap<String, Long>()
    private val USB_ATTACH_DEBOUNCE_MS = 3_000L

    /**
     * W1: ручной `disconnect()` убил цикл `autoConnectBonded()`
     * (`return@launch` при `autoConnectStopped`). Физическое событие
     * (attach/detach) сбрасывает стоп и, если цикл мёртв, перезапускает его.
     */
    private fun restartAutoConnectBonded() {
        autoConnectJob?.cancel()
        autoConnectStopped = false
        autoConnectBonded()
    }

    /**
     * Кабель воткнут — авто-подключение на USB (U4: публичная, MainActivity
     * зовёт напрямую). Решение — pure `TransportPolicy.usbAttachAction`;
     * `hardLock` не блокирует (вариант A: кабель = явная команда оператора).
     * Дебаунс записывается ТОЛЬКО при принятом решении (CONNECT_USB /
     * REQUEST_PERMISSION / toast из-за выключенного флага), не при IGNORE —
     * иначе `switchInProgress` съест дебаунс и подав он следующий реальный
     * attach. Grant в диалоге дойдёт в `usbPermissionReceiver` MainActivity
     * (U2) → `switchToUsb()`.
     */
    fun handleUsbAttach(device: android.hardware.usb.UsbDevice) {
        if (!isKnownMeshtasticAttach()) return
        val manager = getSystemService(UsbManager::class.java) ?: return
        val alreadyUsbConnected = (link.status.value as? LinkManager.Status.Connected)
            ?.label?.startsWith("USB ") == true
        val decision = TransportPolicy.usbAttachAction(
            isCandidate = true,
            hasPermission = manager.hasPermission(device),
            alreadyUsbConnected = alreadyUsbConnected,
            switchInProgress = switchInProgress,
        )
        if (decision == TransportPolicy.UsbAttachDecision.IGNORE) return
        synchronized(lastUsbAttachByDevice) {
            if (isUsbAttachDebounced(
                    lastUsbAttachByDevice[device.deviceName],
                    System.currentTimeMillis(), USB_ATTACH_DEBOUNCE_MS,
                )
            ) return
            lastUsbAttachByDevice[device.deviceName] = System.currentTimeMillis()
        }
        if (!AutoSwitchFeature.isEnabled(this)) {
            toast("USB-пеленгатор подключён — нажмите «Heltec (USB)» для связи")
            return
        }
        if (autoConnectStopped) restartAutoConnectBonded()
        when (decision) {
            TransportPolicy.UsbAttachDecision.CONNECT_USB -> switchToUsb()
            TransportPolicy.UsbAttachDecision.REQUEST_PERMISSION -> {
                runCatching { usb.requestPermission(device) }
                    .onFailure { toast("USB-пеленгатор найден — разрешите доступ") }
                toast("разрешите доступ в диалоге — подключение выполнится автоматически")
            }
            TransportPolicy.UsbAttachDecision.IGNORE -> Unit // недостижимо: отфильтровано выше
        }
    }

    /** Select USB before BLE auto-connect can start scanning (v5.8.1 S2). */
    private suspend fun checkUsbPresenceOnStartup() {
        delay(500)
        if (manualLock == TransportPolicy.Transport.USB) return
        val selected = pickStartupUsb(currentUsbCandidates()) ?: return
        val device = usb.allUsbDevices().first { it.deviceName == selected.name }
        handleUsbAttach(device)
    }

    /**
     * Автоподключение при запуске: ищем среди забондированных в ОС устройств
     * тот, что сейчас вещает, и подключаемся без участия пользователя.
     * Повторяем с паузой, пока не подключимся; после ручного «disconnect»
     * не навязываемся до перезапуска сервиса.
     */
    private fun autoConnectBonded() {
        autoConnectJob = scope.launch {
            /* Диагностика конкуренции двух сборок (com.example.loranav vs .debug):
               узел не advertising, пока держит GATT-линк другой процесс/сборка.
               3 пустых скан-окна подряд → причина видна и в UI (connection),
               и в logcat. Счётчик сбрасывается при успехе или смене bonded-состава. */
            var emptyScanWindows = 0
            var lastBondedKey: String? = null
            var btOffReported = false
            while (true) {
                if (autoConnectStopped) return@launch
                // v5.8 ч.2: оператор явно выбрал USB — автоподключение к BLE
                // не навязываемся (взаимное исключение на уровне приложения).
                if (manualLock == TransportPolicy.Transport.USB) {
                    /* v5.8.1 2.4: если USB-устройство физически пропало —
                       лок мёртв, сбрасываем и продолжаем BLE-поиск. */
                    val candidates = currentUsbCandidates()
                    if (isUsbLockStale(true, candidates)) {
                        manualLock = null
                        hardLock = false
                        usbRetryCount = 0
                        delay(5_000)
                        continue
                    }
                    delay(5_000)
                    continue
                }
                val status = link.status.value
                val bondedNow = RadioTransports.bondedBle(this@NavigatorService).map { it.address }
                if (com.example.loranav.BuildConfig.DEBUG) {
                    Log.w(TAG, "autoconnect: status=$status bonded=$bondedNow")
                }
                // v5.8.2: радио выключено — честная диагностика один раз на
                // эпизод (флаг btOffReported), emptyScanWindows НЕ наращиваем
                // (иначе ложное «другая сборка»). Цикл сам подхватит узел
                // при возврате радио — перезапуск не нужен.
                if (!btAdapterEnabled()) {
                    if (!btOffReported) {
                        btOffReported = true
                        pushUiState(
                            connection = TransportPolicy.bleRadioDiagnostic(false, bondedNow.size)!!,
                        )
                    }
                    delay(5_000)
                    continue
                }
                if (btOffReported) btOffReported = false
                val bondedKey = bondedNow.sorted().joinToString(",")
                if (bondedKey != lastBondedKey) {
                    lastBondedKey = bondedKey
                    emptyScanWindows = 0
                }
                if (status is LinkManager.Status.Connected || status is LinkManager.Status.Connecting) {
                    delay(5_000)
                    continue
                }
                val address = findBondedRadio()
                if (address != null) {
                    emptyScanWindows = 0
                    pushUiState(connection = "BLE $address — подключение…")
                    runCatching {
                        val pair = RadioTransports.bleByAddress(address)
                        link.connect(pair.first, pair.second, "BLE $address")
                    }.onFailure {
                        pushUiState(connection = "автоподключение: узел не в эфире, повтор…")
                    }
                } else if (bondedNow.isNotEmpty()) {
                    // Bonded-узел есть, но эфир пуст: 3 скан-окна подряд без рекламы.
                    emptyScanWindows++
                    if (emptyScanWindows >= SILENT_NODE_WARN_WINDOWS) {
                        val msg = "спаренный узел не вещает — вероятно, подключён к другой сборке/приложению " +
                            "(проверьте com.example.loranav vs .debug), force-stop конкурента или передёрните питание узла"
                        Log.w(TAG, "autoconnect: $msg (bonded=$bondedNow, пусто $emptyScanWindows окон)")
                        pushUiState(connection = msg)
                    }
                } else {
                    emptyScanWindows = 0
                }
                delay(if (address != null) 10_000 else AUTOCONNECT_RETRY_MS)
            }
        }
    }

    /**
     * Забондированные станции, которые реально вещают: сначала кэш скана,
     * иначе одно скан-окно в поиске рекламы любой спаренной станции.
     */
    private suspend fun findBondedRadio(): String? {
        // v5.8.2: радио выключено — не жечь 12-с окно скана впустую.
        if (!btAdapterEnabled()) return null
        if (!MeshtasticBle().hasScanPermissions(this)) return null
        val bonded = RadioTransports.bondedBle(this)
        if (bonded.isEmpty()) return null
        val addrs = bonded.map { it.address.uppercase() }.toSet()
        // 1) Уже слышали в эфире за последнюю минуту — подключаемся без скана
        val cached = RadioTransports.recentBroadcastAddress(addrs)
        if (cached != null) return cached
        // 2) Скан-окно: ждём рекламу любой спаренной станции
        return try {
            withTimeoutOrNull(BONDED_SCAN_WINDOW_MS) {
                ble.scan().first { it.address.uppercase() in addrs }
            }?.address
        } catch (_: Exception) {
            null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+ требует startForeground() из onStartCommand. Тип FGS выбираем
        // по фактически выданным разрешениям (extras от MainActivity):
        //  - нет BLUETOOTH_CONNECT → тип location (без SecurityException);
        //  - нет и локации → не стартуем FGS вовсе (сервис живёт только по bind).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val btOk = intent?.getBooleanExtra(EXTRA_FGS_BT, false) == true
            val locOk = intent?.getBooleanExtra(EXTRA_FGS_LOCATION, false) == true
            if (btOk || locOk) {
                // extras могут отстать от реальности: разрешение на геолокацию
                // выдают уже ПОСЛЕ старта сервиса, а тип FGS потом не апгрейдится
                // сам. Пересчитываем тип по фактически выданным разрешениям —
                // иначе на Android 14+ requestLocationUpdates отвалится по
                // SecurityException и GPS будет молчать весь сеанс.
                val realBt = currentBtOk()
                val realLoc = currentLocOk()
                if (realBt || realLoc) {
                    runCatching { startForegroundCompatInternal(realBt, realLoc) }
                        .onFailure { toast("foreground: ${it.message}") }
                }
            }
        }
        return START_STICKY
    }

    /** BT-разрешения фактически выданы (для типа FGS, а не «поextras») */
    private fun currentBtOk(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED

    /** ТОЧНАЯ геолокация выдана (FINE): только она даёт GNSS-фиксы для навигации. */
    private fun currentLocOk(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    override fun onDestroy() {
        /* B5: сначала отменяем отложенную перерегистрацию compass-листенера,
           иначе coroutine может зарегистрировать listener уже после onDestroy. */
        frozenRecoveryJob?.cancel()
        frozenRecoveryJob = null
        // C2: снимаем сенсорный листенер ДО отмены scope и остановки потока —
        // иначе кадр может прийти в мёртвый Handler.
        runCatching { rotationSensor?.let { sensorManager?.unregisterListener(compassListener) } }
        /* B5: снять магнитометр и акселерометр (T2/T3) — иначе поток живёт
           после сервиса. */
        runCatching { sensorManager?.unregisterListener(magnetometerListener) }
        runCatching { accelSensor?.let { sensorManager?.unregisterListener(accelListener) } }
        tickerJob?.cancel()
        runCatching { unregisterReceiver(usbDetachReceiver) }
        runCatching { unregisterReceiver(usbAttachReceiver) }
        stopGps()
        // T1.5: состояние компаса сбрасывается вместе с сервисом.
        axisHold.reset()
        magneticHealth.reset()
        freezeDetector.reset()
        frozenRecoveryCount = 0
        frozenSinceMs = 0L
        rotationAccuracy = null
        lastRotationFrameElapsedMs = 0L
        /* B6: сброс состояния tilt-гейта и cross-check accel+mag вместе с
           сервисом (иначе следующий сеанс наследует latch/EMA предыдущего). */
        amHold.reset()
        haveAccel = false
        haveMag = false
        tiltUntrusted = false
        useAccelMag = false
        rvDisagreeSinceMs = AzimuthEstimator.NO_TIMER
        rvAgreeSinceMs = AzimuthEstimator.NO_TIMER
        gravityZ = 0.0
        gravityNorm = 0.0
        lastAccelFrameMs = 0L
        diagMagAzRV = Double.NaN
        diagAzAM = Double.NaN
        diagDelta = Double.NaN
        diagTilt = Double.NaN
        /* T3.3.3: освободить ресурсы сонификации и wake-lock вместе с сервисом:
           unacquired release бросает исключение — поэтому isHeld. */
        runCatching {
            sessionWakeLock?.takeIf { it.isHeld }?.release()
            sessionWakeLock = null
        }
        runCatching { toneGen?.release() }
        runCatching { vibrator?.cancel() }
        /* T1.6: flush/close файла сессии выполняем на том же single-thread IO
           dispatcher, где писали, и до scope.cancel(), чтобы буфер гарантированно
           попал на диск. */
        runCatching {
            kotlinx.coroutines.runBlocking(logDispatcher) {
                withContext(NonCancellable) {
                    closeSessionLogFile()
                }
            }
        }.onFailure { Log.w(TAG, "sessionLog: закрытие не удалось: ${it.message}") }
        // BLE должен закрыться даже при отмене scope: disconnect в NonCancellable
        // (иначе scope.cancel() убивал корутину до client.disconnect()).
        runCatching {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                withContext(NonCancellable) { link.disconnect() }
            }
        }
        scope.cancel()
        // C1: поток движка гасим последним — все задачи scope уже отменены.
        engineThread.quitSafely()
        super.onDestroy()
    }

    fun startForegroundCompat() = startForegroundCompatInternal(true, true)

    // ── Публичные команды (вызываются из Activity через binder) ─────────────

    fun connectBleByAddress(address: String) = runIo {
        // v5.8 ч.2: soft-lock BLE — автоподключение bonded больше не уводит
        // оператора на другой транспорт; hardLock ставится по link.ownNode.
        manualLock = TransportPolicy.Transport.BLE
        usbRetryCount = 0
        val (identity, provider) = RadioTransports.bleByAddress(address)
        link.connect(identity, provider, "BLE $address")
    }

    /** Сканировать BLE [timeoutMs] и вернуть только реально вещающие станции. */
    fun scanBle(timeoutMs: Long = 10000) {
        // v5.8.2: радио выключено — честный toast + пустой результат, без скана.
        if (!btAdapterEnabled()) {
            toast(TransportPolicy.bleRadioDiagnostic(false, RadioTransports.bondedBle(this).size)!!)
            onBleResults?.invoke(emptyList())
            return
        }
        scope.launch {
            val list = mutableListOf<BleCandidate>()
            val seen = mutableSetOf<String>()
            val scanDeadline = System.currentTimeMillis() + timeoutMs
            runCatching {
                // take(): корректная остановка потока по таймауту. CancellationException
                // внутри collect() убивал скан мгновенно — список всегда пустой.
                ble.scan().takeWhile {
                    System.currentTimeMillis() < scanDeadline
                }.collect { r ->
                    // Кэшируем рекламный пакет: connectBle по этому адресу подключится
                    // напрямую (без повторного скана) и переживёт реконнекты.
                    RadioTransports.cacheRadio(r)
                    if (seen.add(r.address)) {
                        val known = link.allNodes.value.values.firstOrNull {
                            it.longName?.contains(r.name.orEmpty(), true) == true
                        }
                        list += BleCandidate(
                            name = r.name ?: "Meshtastic",
                            address = r.address,
                            rssi = r.rssi,
                            nodeName = known?.longName ?: known?.shortName,
                            hasPosition = known?.lat != null,
                        )
                    }
                }
            }.onFailure { toast("скан BLE: ${it.message}") }
            onBleResults?.invoke(list)
        }
    }

    /**
     * Список USB-портов пеленгатора (кнопка «Heltec (USB)»). v5.8 ч.2:
     * БЕЗУСЛОВНЫЙ авто-коннект убран — если линк жив, решение идёт через
     * [TransportPolicy] (TOAST_AVAILABLE / ATOMIC_SWITCH), не коннект в лоб.
     * Пустой список = предложение проверить OTG/разрешение (toast в Activity).
     */
    fun listUsbPorts() {
        val ports = usb.listPorts()
        onUsbPorts?.invoke(ports.map { it.name })
        if (ports.isEmpty()) return
        val decision = TransportPolicy.transportDecision(
            statusConnected = link.status.value is LinkManager.Status.Connected,
            lock = manualLock,
            hardLock = hardLock,
            retryCount = usbRetryCount,
            otherAttached = true,
            otherEnumerated = true,
        )
        when (decision) {
            is TransportPolicy.Action.TOAST_AVAILABLE -> toast(
                "Второй транспорт доступен: «ПЕРЕЙТИ НА ${decision.transport.name}»",
            )
            is TransportPolicy.Action.ATOMIC_SWITCH ->
                atomicSwitchTransport(TransportPolicy.Transport.USB, ports.first().name)
            else -> connectUsb(ports.first().name)
        }
    }

    fun connectUsb(portName: String) = runIo {
        // v5.8 ч.2: soft-lock USB (hard-lock придёт по link.ownNode != null).
        manualLock = TransportPolicy.Transport.USB
        usbRetryCount = 0
        runCatching {
            val (identity, provider) = RadioTransports.usbSerial(this@NavigatorService, portName)
            link.connect(identity, provider, "USB $portName")
        }.onFailure {
            /* v5.8.1 2.5: неудачный коннект при мягком локе — не оставляем
               USB-лок вечным, иначе autoConnectBonded стоит впустую. */
            if (manualLock == TransportPolicy.Transport.USB && !hardLock &&
                link.status.value !is LinkManager.Status.Connected
            ) {
                manualLock = null
                usbRetryCount = 0
                toast("транспорт не восстановлен — авто-выбор")
            }
            throw it
        }
    }

    /**
     * v5.8.1 S3: кабель выдернут — снимаем USB-локи и разрешаем autoConnectBonded
     * вернуться на BLE. Второй link.connect НЕ зовём: автоподключение подхватит само.
     */
    private fun handleUsbDetach(portName: String, reason: String = "detached") {
        // W1: ручной disconnect мог убить цикл autoConnectBonded — detach
        // оживляет BLE-авто (до идемпотентного guard'а, чтобы оживление
        // работало и когда USB-сессии уже нет).
        if (autoConnectStopped) restartAutoConnectBonded()
        // v5.8.2 WP-3: идемпотентность — повторные тики watchdog не спамят
        // toast/отключение: не-USB-сессия и нет USB-лока → ничего не было.
        val currentLabel = (link.status.value as? LinkManager.Status.Connected)?.label
        if (manualLock != TransportPolicy.Transport.USB &&
            !wasUsbSession(sessionTransport, currentLabel)
        ) return
        Log.w(TAG, "usb: detach reason=$reason port=$portName")
        usbRetryJob?.cancel()
        usbRetryJob = null
        val hadUsbLock = manualLock == TransportPolicy.Transport.USB
        val label = (link.status.value as? LinkManager.Status.Connected)?.label
        val wasUsb = wasUsbSession(sessionTransport, label)
        val bleBonded = RadioTransports.bondedBle(this).isNotEmpty()
        val action = TransportPolicy.usbDetachAction(hadUsbLock, bleBonded)
        if (hadUsbLock) {
            manualLock = null
            hardLock = false
            usbRetryCount = 0
        }
        if (wasUsb) {
            scope.launch {
                runCatching { link.disconnect() }
                pushUiState(connection = "USB отключён — переход на BLE…")
            }
        }
        /* v5.8.1 WP-3: текст toast из чистой политики; второй connect не зовём —
           ATOMIC_SWITCH(BLE) означает «autoConnectBonded подхватит сам». */
        toast(
            when (action) {
                is TransportPolicy.Action.ATOMIC_SWITCH ->
                    "USB отключён — возврат на ${action.transport.name}"
                else -> "USB отключён — авто-выбор транспорта"
            },
        )
    }

    /**
     * v5.8.1 S1 (WP-4): рабочая кнопка «USB». Порт найден → атомарный switch,
     * если жив BLE-линк; иначе прямой connect. Порт не найден → toast.
     */
    fun switchToUsb() {
        val port = usb.listPorts().firstOrNull()
        if (port == null) {
            toast("USB-устройство не найдено — проверьте OTG/кабель")
            return
        }
        val label = (link.status.value as? LinkManager.Status.Connected)?.label
        if (link.status.value is LinkManager.Status.Connected && label?.startsWith("BLE") == true) {
            atomicSwitchTransport(TransportPolicy.Transport.USB, port.name)
        } else {
            connectUsb(port.name)
        }
    }

    /** v5.8.1 S1 (WP-4): рабочая кнопка «BLE»: атомарный switch, поиск станции внутри. */
    fun switchToBle() {
        atomicSwitchTransport(TransportPolicy.Transport.BLE, "")
    }

    fun disconnect() = runIo {
        autoConnectStopped = true
        // v5.8 ч.2: ручной disconnect снимает оба лока — оператор разорвал связь,
        // политика больше не считает транспорт «своим».
        manualLock = null
        hardLock = false
        usbRetryCount = 0
        link.disconnect()
    }

    /**
     * v5.8 ч.2: атомарный switch транспорта в ОДНОМ scope.launch на потоке
     * движка: disconnect → ждём Disconnected (таймаут 2.5 с, но connect
     * в ЛЮБОМ случае — на MIUI/Xiaomi disconnect+close идёт 1.5–2.5 с,
     * TimeoutCancellationException оборвал бы switch) → connect(new).
     * Лок ставится НЕ здесь, а коллектором link.status по факту Connected
     * нового транспорта.
     */
    private fun atomicSwitchTransport(target: TransportPolicy.Transport, portName: String) {
        pushUiState(connection = "ПЕРЕКЛЮЧЕНИЕ ТРАНСПОРТА…")
        switchInProgress = true
        scope.launch {
            try {
                runCatching {
                    link.disconnect()
                    withTimeoutOrNull(2_500) {
                        link.status.first { it is LinkManager.Status.Disconnected }
                    }
                    when (target) {
                        TransportPolicy.Transport.USB -> {
                            val (identity, provider) =
                                RadioTransports.usbSerial(this@NavigatorService, portName)
                            link.connect(identity, provider, "USB $portName")
                        }
                        TransportPolicy.Transport.BLE -> {
                            val address = findBondedRadio() ?: run {
                                toast("BLE-станция не найдена в эфире")
                                return@launch
                            }
                            val (identity, provider) = RadioTransports.bleByAddress(address)
                            link.connect(identity, provider, "BLE $address")
                        }
                    }
                }.onFailure { toast("switch: ${it.message}") }
            } finally {
                /* v5.8.1 2.6: флаг снимаем в finally — Disconnected от нашего
                   же disconnect() не должен запускать retry во время switch. */
                switchInProgress = false
            }
        }
    }

    /**
     * v5.8 ч.2: retry того же транспорта: до 3 попыток с задержкой 3 с,
     * только при hardLock + второй транспорт проenumerated (решение из
     * TransportPolicy.RETRY_SAME); по исчерпании — сброс счётчика.
     */
    private fun retrySameTransport() {
        val target = manualLock ?: return
        usbRetryJob?.cancel()
        usbRetryJob = scope.launch {
            try {
                while (usbRetryCount < TransportPolicy.MAX_RETRY_SAME) {
                    delay(3_000)
                    usbRetryCount++
                    if (link.status.value is LinkManager.Status.Connected) return@launch
                    when (target) {
                        TransportPolicy.Transport.USB -> {
                            val port = usb.listPorts().firstOrNull()?.name
                            if (port == null) {
                                // v5.8.1 2.5: порт пропал — мёртвая петля закрыта:
                                // сбрасываем локи, разрешаем авто-выбор транспорта.
                                manualLock = null
                                hardLock = false
                                usbRetryCount = 0
                                toast("транспорт не восстановлен — авто-выбор")
                                return@launch
                            }
                            val (identity, provider) =
                                RadioTransports.usbSerial(this@NavigatorService, port)
                            link.connect(identity, provider, "USB $port")
                        }
                        TransportPolicy.Transport.BLE -> {
                            val address = findBondedRadio()
                            if (address == null) {
                                manualLock = null
                                hardLock = false
                                usbRetryCount = 0
                                toast("транспорт не восстановлен — авто-выбор")
                                return@launch
                            }
                            val (identity, provider) = RadioTransports.bleByAddress(address)
                            link.connect(identity, provider, "BLE $address")
                        }
                    }
                }
                /* v5.8.1 2.5: цикл исчерпан без успеха — локи снимаются,
                   автоподключение снова свободно. */
                manualLock = null
                hardLock = false
                usbRetryCount = 0
                toast("транспорт не восстановлен — авто-выбор")
            } finally {
                usbRetryJob = null
            }
        }
    }

    /* C3: публичные команды приходят из Activity (main-поток), а движок живёт
       на engine-thread. ВСЕ мутации engine/link — через scope.launch, иначе
       гонки состояния. Чтение StateFlow (link.allNodes.value и т.п.)
       thread-safe и остаётся как есть. */

    /**
     * Выбрать маяк; запускает авто-пинги (want_response).
     *
     * v5.3: GPS lifecycle fix — GPS stops ONLY in onDestroy(), never here.
     * Previously, stopGps() in the deselect branch killed the subscription
     * and the reselect path never restarted it, so own_fix_max_gap_s reached
     * 3623s in session-20261226-190542. Now:
     *  - selectNode(nodeNum != null): if (!gpsStarted) startGps() BEFORE startPingLoop.
     *  - selectNode(null): keep resetForNode(), stopPings(), flushSessionLogFile() —
     *    but DO NOT stop GPS.
     *  - Ticker self-heal: if engine.selectedNode != null && !gpsStarted && currentLocOk()
     *    → startGps() (rate-limited Log.w "gps: self-heal").
     */
    fun selectNode(nodeNum: Long?) {
        scope.launch {
            Log.d(TAG, "selectNode: nodeNum=$nodeNum gpsStarted=$gpsStarted")
            engine.selectedNode = nodeNum
            engine.resetForNode()
            link.stopPings()
            
            // v5.3: On deselect, flush log but DO NOT stop GPS.
            if (nodeNum == null) {
                flushSessionLogFile()
            } else {
                // v5.2 §3 (спека v5.1 §3.5): авто-пассив — выбор узла-маяка
                // заводит пассивный сбор «живой модели круга» без нажатия
                // кнопки (дефолт false в движке).
                engine.autoPassiveCollect = true
                // v5.3: Ensure GPS is running before starting ping loop.
                if (!gpsStarted) {
                    Log.w(TAG, "selectNode: GPS not started, starting now")
                    startGps()
                }
            }
            
            // T2.1: смена маяка — пинг-петля стартует с текущего решения о темпе
            // (скан не идёт → консервативные 12 с; LinkManager гейтит ускорение).
            currentPingPeriodMs = engine.desiredPingPeriodMs()
            if (nodeNum != null) link.startPingLoop(nodeNum)
            Log.d(TAG, "selectedNode set to: ${engine.selectedNode}")
        }
    }

    fun pingNow() {
        scope.launch { engine.selectedNode?.let { link.startPingLoop(it) } }
    }

    /** Запустить прогон скана (8 бинов × 45°, свободный оборот + МНК-фит). */
    fun startScan360() {
        scope.launch { engine.startScan360() }
    }

    /** Остановить скан вручную: результат по накопленному (gate может быть LOW). */
    fun stopScan360() {
        scope.launch { engine.stopScan360() }
    }

    /** Set the explicit arrow mode (HOT_COLD, SCAN_360, AUTO). */
    fun setArrowMode(mode: com.example.loranav.core.NavigatorEngine.ArrowMode) {
        scope.launch { engine.setArrowMode(mode) }
    }

    /** Освежить список активным опросом онлайн-узлов (не всей node-db). */
    fun pingAllNodes() {
        scope.launch {
            Log.d(TAG, "📡 pingAllNodes: online ${link.onlineNodes.value.size} of ${link.allNodes.value.size}")
            link.pingAllNodes()
        }
    }

    /**
     * Азимут телефона в движок и в кольцо скана.
     *
     * @param deg          истинный азимут, градусы
     * @param fusionIsGame true — GAME_ROTATION_VECTOR (нет магнитометра)
     * @param accuracy     SENSOR_STATUS_* от onAccuracyChanged; null — не сообщалась.
     *   Раньше точность терялась на этом стыке и размагниченный магнитометр
     *   выглядел как достоверный курс («повернул на запад — стрелка на востоке»).
     */
    /**
     * T1.5: состояние компаса (гистерезис оси + угловой EMA азимута) и
     * точность fusion-датчика живут В СЕРВИСЕ: MainActivity только форвардит
     * сырую матрицу поворота. Состояние переживает пересоздание Activity и
     * сбрасывается вместе с сервисом (onDestroy) и разрывом потока сенсора.
     */
    private val axisHold = AzimuthEstimator.AxisHold()
    private var rotationAccuracy: Int? = null

    @Volatile
    private var rotationFusionIsGame = false

    /* ── B6: tilt-гейт + cross-check ROTATION_VECTOR против accel+mag ─────────
       Все поля живут НА engine-thread (сенсорные события доставляются туда),
       отдельная синхронизация не нужна. Дwell-таймеры — на МОНОТОННЫХ часах
       (event.timestamp), wall-clock при подкрутке NTP сорвал бы их. */
    private val lastAccel = FloatArray(3)
    private val lastMag = FloatArray(3)
    private var haveAccel = false
    private var haveMag = false
    private var tiltUntrusted = false
    private var gravityZ = 0.0
    private var gravityNorm = 0.0
    private var lastAccelFrameMs = 0L
    private var rvDisagreeSinceMs = AzimuthEstimator.NO_TIMER
    private var rvAgreeSinceMs = AzimuthEstimator.NO_TIMER
    private var useAccelMag = false
    private val amHold = AzimuthEstimator.AxisHold()
    private val amMatrix = FloatArray(9)
    private val amOrientation = FloatArray(3)

    /** B6: последняя диагностика cross-check для 2-секундной строки «compass:». */
    @Volatile private var diagMagAzRV = Double.NaN
    @Volatile private var diagAzAM = Double.NaN
    @Volatile private var diagDelta = Double.NaN
    @Volatile private var diagTilt = Double.NaN

    /**
     * Момент последнего кадра сенсора — watchdog разрыва потока (> RESET_GAP_MS).
     * B4: МONOТОННОЕ время (elapsedRealtime из event.timestamp) — зазоры
     * между событиями сенсора корректно мерить только им.
     */
    private var lastRotationFrameElapsedMs = 0L

    /**
     * Кадр rotation-вектора от Activity: сервис сам считает истинный азимут
     * ([AzimuthEstimator.trueAzimuthHeld]) и зовёт [setHeading].
     *
     * @param matrix     9 элементов SensorManager.getRotationMatrixFromVector
     * @param absR8      |R[8]| — косинус наклона (ТОЛЬКО диагностика; B1:
     *   выбор оси — по горизонтальным проекциям внутри trueAzimuthHeld)
     * @param declination магнитное склонение (Activity считает по GeomagneticField)
     * @param nowMs      МONOТОННОЕ время кадра, мс (event.timestamp/1_000_000,
     *   elapsedRealtime). Таблица часов проекта: AxisHold/EMA живут на
     *   монотонных часах; wall-clock (setHeading/scan) подмешивается внутри.
     */
    fun onRotationMatrix(matrix: FloatArray, absR8: Float, declination: Double, nowMs: Long) {
        // Разрыв потока > RESET_GAP_MS: AxisHold сбрасывает EMA внутри
        // smoothAzimuth, но выбор оси должен начать заново с дефолта.
        // gripOverride (B2) при разрыве НЕ сбрасываем — это решение
        // пользователя, а не состояние потока.
        if (lastRotationFrameElapsedMs != 0L && nowMs - lastRotationFrameElapsedMs > AzimuthEstimator.RESET_GAP_MS) {
            val grip = axisHold.gripOverride
            axisHold.reset()
            axisHold.gripOverride = grip
        }
        lastRotationFrameElapsedMs = nowMs
        val deg = AzimuthEstimator.trueAzimuthHeld(
            matrix, absR8, declination, axisHold, nowMs, magnetOk = magneticOk,
        )
        lastAbsR8 = absR8

        /* B6: SINGLE-PASS cross-check ROTATION_VECTOR против accel+mag и выбор
           источника. DECISION (latch/tilt) — чистые функции AzimuthEstimator;
           здесь только сенсорные данные и ЕДИНСТВЕННЫЙ setHeading на кадр.
           Двойной setHeading записал бы два разных угла в кольцо скана →
           фиктивная omegaNow() (2026 °/с в полевом логе) и неверные бины. */
        var chosen = deg
        if (haveAccel && haveMag &&
            android.hardware.SensorManager.getRotationMatrix(amMatrix, null, lastAccel, lastMag)
        ) {
            android.hardware.SensorManager.getOrientation(amMatrix, amOrientation)
            val azAmRaw = AzimuthEstimator.accelMagAzimuth(amOrientation, declination)
            // amHold — ОТДЕЛЬНЫЙ AxisHold: сырой azAM шумит ±5–15° на ходу,
            // в кольцо скана публикуется только сглаженное значение.
            val azAM = AzimuthEstimator.smoothAzimuth(azAmRaw, amHold, nowMs, 180.0)
            val delta = Geo.angularDistance(deg, azAM)
            diagMagAzRV = deg
            diagAzAM = azAM
            diagDelta = delta
            val decision = AzimuthEstimator.updateSourceLatch(
                useAccelMag, rvDisagreeSinceMs, rvAgreeSinceMs, delta, nowMs,
            )
            if (decision.changed) {
                useAccelMag = decision.useAccelMag
                rvDisagreeSinceMs = decision.rvDisagreeSinceMs
                rvAgreeSinceMs = decision.rvAgreeSinceMs
                Log.w(
                    TAG,
                    "compass: источник курса → ${if (useAccelMag) "accel+mag" else "ROTATION_VECTOR"} " +
                        "(delta=${"%.1f".format(delta)}°, useAM=$useAccelMag)",
                )
            } else {
                rvDisagreeSinceMs = decision.rvDisagreeSinceMs
                rvAgreeSinceMs = decision.rvAgreeSinceMs
            }
            chosen = if (useAccelMag) azAM else deg
        } else {
            diagMagAzRV = deg
            diagAzAM = Double.NaN
            diagDelta = Double.NaN
        }

        /* B5: проброс достоверности в движок — magneticUnreliable (Т2) и
           matrixFrozen (Т3)参与 compassUntrusted и бейджей компаса.
           B6: axisUntrusted additionally when the phone is tilted (tilt gate). */
        setHeading(
            chosen, rotationFusionIsGame, rotationAccuracy,
            magneticUnreliable = !magneticOk,
            matrixFrozen = freezeDetector.frozen(nowMs),
            axisUntrusted = !axisHold.azimuthTrusted || tiltUntrusted,
        )
        // Секция 0.3: хук для трейса — текущая ось в движок.
        engine.lastAxisFlat = true
    }

    /** B4: |R[8]| последнего кадра компаса (диагностика хвата для UI). */
    @Volatile
    private var lastAbsR8: Float = 0f

    /**
     * B6: бейдж «переход хвата» больше не обновляется — ось зафиксирована (+Y).
     * Поле оставлено для совместимости UiState.gripTransition (всегда false).
     */
    @Volatile
    @Suppress("unused")
    private var gripTransitionUntilMs: Long = 0L

    /**
     * B2/A7: команда хвата. Оператор использует ТОЛЬКО горизонтальный хват
     * (+Y, верх телефона вперёд) — ось в азимуте зафиксирована жёстко
     * ([AzimuthEstimator.trueAzimuthHeld] всегда ставит flatAxis = true),
     * поэтому команда стала no-op: выбор оси пользователю больше не отдаётся,
     * а toast лишь подтверждает фактическое состояние хвата.
     *
     * @param mode аргумент игнорируется (legacy-вызовы bridge.js сохранены).
     */
    @Suppress("UNUSED_PARAMETER")
    fun setGripOverride(mode: String) {
        toast("Хват зафиксирован: горизонтальный (+Y)")
    }

    /** Точность fusion-датчика (SENSOR_STATUS_*) — форвардит MainActivity. */
    fun setRotationAccuracy(accuracy: Int) {
        rotationAccuracy = accuracy
    }

    fun setHeading(deg: Double, fusionIsGame: Boolean = false, accuracy: Int? = null) {
        setHeading(deg, fusionIsGame, accuracy,
            magneticUnreliable = !magneticOk,
            matrixFrozen = false)
    }

    /** B5: полный вариант с достоверностью магнитометра и залипанием. */
    fun setHeading(
        deg: Double,
        fusionIsGame: Boolean = false,
        accuracy: Int? = null,
        magneticUnreliable: Boolean = false,
        matrixFrozen: Boolean = false,
        axisUntrusted: Boolean = false,
    ) {
        engine.setHeading(deg, fusionIsGame, accuracy,
            magneticUnreliable = magneticUnreliable, matrixFrozen = matrixFrozen,
            axisUntrusted = axisUntrusted)
        // Кольцо азимута для скана: пакет атрибутируется по heading в момент
        // приёма (интерполяция), поэтому компас должен литься в scan непрерывно.
        // WALL-CLOCK намеренно (кольцо коррелирует с временем приёма пакетов).
        engine.scanOnHeading(System.currentTimeMillis(), deg)
        // Лёгкий поток азимута: 10–20 Гц напрямую в WebView без полного onState
        _heading.tryEmit(deg)
    }

    // ── C2: компас в сервисе (раньше — MainActivity.onResume/onPause) ──────
    // Курс живёт, пока жив сервис: экран выключен / Activity на паузе —
    // engine.headingDeg продолжает обновляться, scan-бины копятся, сонификация
    // работает. События сенсора доставляются НА engineHandler (не main):
    // сенсорный поток и движок на ОДНОМ потоке — состояние компаса не
    // требует синхронизации.

    private var sensorManager: android.hardware.SensorManager? = null
    private var rotationSensor: android.hardware.Sensor? = null

    /** B5/Т2: достоверность магнитометра по нормам поля (чистый объект). */
    private val magneticHealth = com.example.loranav.core.MagneticHealth()

    /** B5/Т3: детектор залипшей fusion-матрицы (чистый объект). */
    private val freezeDetector = com.example.loranav.core.RotationFreezeDetector()

    /** B5/Т2: последний замер нормы магнитного поля, мкТл (для лога). */
    @Volatile
    private var lastMagNormUtl: Double = Double.NaN

    /** B5/Т2: ожидаемая норма поля по модели WMM, мкТл (кэш, как declination). */
    private var expectedFieldUtl: Double = 0.0

    /** B5/Т3: счётчик попыток recovery от залипания, не чаще R1/R2. */
    private var frozenRecoveryCount = 0
    private var frozenRecoveryAtMs = 0L
    private var frozenSinceMs = 0L
    /** Отложенная перерегистрация compass-листенера после recovery r2. */
    private var frozenRecoveryJob: Job? = null

    /**
     * B5/Т3: последний кадр акселерометра — «доказательство», что телефон в руках.
     * B6: дополнительно — сырьё для tilt-гейта: EMA гравитации (τ≈500 мс) по
     * монотонным часам event.timestamp; наклон считается в onRotationMatrix.
     * accel содержит линейное ускорение ходьбы, поэтому сырой наклон publishing
     * запрещён — только EMA + гистерезис (иначе compassUntrusted мигает).
     */
    private val accelListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(event: android.hardware.SensorEvent) {
            if (event.sensor.type != android.hardware.Sensor.TYPE_ACCELEROMETER) return
            val nowMs = event.timestamp / 1_000_000
            freezeDetector.updateAccel(event.values.copyOf(), nowMs)
            val v = event.values
            lastAccel[0] = v[0]; lastAccel[1] = v[1]; lastAccel[2] = v[2]
            haveAccel = true
            val norm = kotlin.math.sqrt(
                (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).toDouble(),
            )
            // g > 1e-3 guard: нулевой/вырожденный вектор не участвует в EMA
            // (иначе acos(NaN) отравил бы tiltUntrusted навсегда).
            if (norm > AzimuthEstimator.GRAVITY_NORM_MIN) {
                val dtMs = if (lastAccelFrameMs == 0L) 0L else nowMs - lastAccelFrameMs
                val (newNorm, newZ) = AzimuthEstimator.gravityEmaStep(
                    gravityNorm, gravityZ, norm, v[2].toDouble(), dtMs,
                )
                gravityNorm = newNorm
                gravityZ = newZ
                lastAccelFrameMs = nowMs
            }
        }

        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
    }

    private var accelSensor: android.hardware.Sensor? = null

    /** B5/Т2: живой ли магнитометр (инверсия вердикта MagneticHealth).
     *
     *  T114: допуск MagneticHealth расширен до ±40 % от ожидаемой нормы —
     * статическое смещение платы больше не должно давать ложный
     *  «МАГНИТОМЕТР НЕДОСТОВЕРЕН», но saturation/failure всё ещё ловится. */
    @Volatile
    private var magneticOk: Boolean = true

    private val compassListener = object : android.hardware.SensorEventListener {
        private val matrix = FloatArray(9)

        override fun onSensorChanged(event: android.hardware.SensorEvent) {
            if (event.sensor.type != android.hardware.Sensor.TYPE_ROTATION_VECTOR &&
                event.sensor.type != android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR
            ) return
            android.hardware.SensorManager.getRotationMatrixFromVector(matrix, event.values)
            /* C2: склонение считаем ЗДЕСЬ (engine-thread) по engine.own и
               КЭШИРУЕМ: пропал GPS-фикс — продолжаем по последней (прыжок
               ~11° на «моргающем» GPS был известным по полевым логам).
               Пересчёт — при смене позиции или раз в 60 с. */
            val declination = compassDeclination()
            val absR8 = kotlin.math.abs(matrix[8])
            val nowWall = System.currentTimeMillis()
            /* Таблица часов: frameElapsed — МONOТОННОЕ (event.timestamp).
               B5/C3: рейт-лимит и gap-watchdog переведены на монотонные
               часы — NTP-подкрутка wall-clock больше не может ни заморозить
               поток, ни сорвать зазоры. Логи — wall. */
            val frameElapsed = event.timestamp / 1_000_000
            if (frameElapsed - lastCompassFeedMs < HEADING_MIN_INTERVAL_MS) return
            lastCompassFeedMs = frameElapsed
            /* B5/Т3: кормим детектор залипания; живые кадры — признак
               восстановления (счётчик recovery сбрасывается). */
            val frozen = freezeDetector.updateRotation(event.values.copyOf(), frameElapsed)
            if (frozen) {
                if (frozenSinceMs == 0L) frozenSinceMs = frameElapsed
                handleFrozenCompass(frameElapsed)
            } else {
                if (frozenSinceMs != 0L) {
                    Log.w(TAG, "compass: fusion ожил после залипания — восстановление")
                    frozenSinceMs = 0L
                    frozenRecoveryCount = 0
                    freezeDetector.reset()
                }
            }
            if (lastFrameElapsedForGap != 0L &&
                frameElapsed - lastFrameElapsedForGap > COMPASS_GAP_LOG_MS
            ) {
                Log.w(TAG, "compass-gap: ${frameElapsed - lastFrameElapsedForGap} мс без событий сенсора")
            }
            lastFrameElapsedForGap = frameElapsed
            /* B6: tilt-гейт пересчитывается КАЖДЫЙ кадр fusion (не только 15 Гц
               лог-строки): наклон меняется быстрее, чем пишется лог. EMA гравитации
               обновляется в accelListener; здесь — только наклон + гистерезис. */
            val tiltNow = AzimuthEstimator.tiltFromGravity(gravityNorm, gravityZ)
            tiltUntrusted = AzimuthEstimator.tiltGateHysteresis(tiltUntrusted, tiltNow)
            diagTilt = tiltNow
            onRotationMatrix(matrix.copyOf(), absR8, declination, frameElapsed)
            if (nowWall - lastCompassLogMs >= COMPASS_LOG_INTERVAL_MS) {
                lastCompassLogMs = nowWall
                val tilt = AzimuthEstimator.tiltFromGravity(gravityNorm, gravityZ)
                Log.w(
                    TAG,
                    "compass: az=${"%.1f".format(engine.headingDeg ?: Double.NaN)} " +
                        "absR8=${"%.2f".format(absR8)} " +
                        "projY=${"%.2f".format(axisHold.projY)} projZ=${"%.2f".format(axisHold.projZ)} " +
                        "flat=${axisHold.flatAxis} game=$rotationFusionIsGame " +
                        "acc=${rotationAccuracy ?: "n/a"} decl=${"%.1f".format(declination)} " +
                        "magNorm=${if (lastMagNormUtl.isNaN()) "n/a" else "%.1f".format(lastMagNormUtl)} " +
                        "magBad=${!magneticOk} frozen=$frozen " +
                        "azTrusted=${axisHold.azimuthTrusted} " +
                        "axisAge=${frameElapsed - axisHold.axisSwitchedAtMs} " +
                        "magAzRV=${if (diagMagAzRV.isNaN()) "n/a" else "%.1f".format(diagMagAzRV)} " +
                        "azAM=${if (diagAzAM.isNaN()) "n/a" else "%.1f".format(diagAzAM)} " +
                        "delta=${if (diagDelta.isNaN()) "n/a" else "%.1f".format(diagDelta)} " +
                        "tilt=${if (tilt.isNaN()) "n/a" else "%.1f".format(tilt)} " +
                        "useAM=$useAccelMag tiltUntrusted=$tiltUntrusted",
                )
            }
        }

        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {
            if (sensor?.type != android.hardware.Sensor.TYPE_ROTATION_VECTOR &&
                sensor?.type != android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR
            ) return
            rotationAccuracy = accuracy
            Log.w(TAG, "compass accuracy: $accuracy")
        }
    }

    private fun startCompass() {
        val sm = getSystemService(Context.SENSOR_SERVICE) as? android.hardware.SensorManager ?: return
        val rv = sm.getDefaultSensor(android.hardware.Sensor.TYPE_ROTATION_VECTOR)
        val sensor = rv ?: sm.getDefaultSensor(android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (sensor == null) {
            Log.w(TAG, "compass: fusion-сенсор недоступен — курс не поступит")
            return
        }
        sensorManager = sm
        rotationSensor = sensor
        /* T1.5: тип fusion-датчика известен здесь до bind MainActivity —
           startCompass() в onCreate() больше не стартует с ложным false. */
        rotationFusionIsGame = sensor.type == android.hardware.Sensor.TYPE_GAME_ROTATION_VECTOR
        // C2: доставляем события НА engineHandler — без перехвата на main.
        sm.registerListener(compassListener, sensor, android.hardware.SensorManager.SENSOR_DELAY_UI, engineHandler)
        /* B5/Т2: магнитометр — норма поля для MagneticHealth (деградация
           по данным, т.к. SENSOR_STATUS на LineageOS застревает в 3). */
        sm.getDefaultSensor(android.hardware.Sensor.TYPE_MAGNETIC_FIELD)?.let { mag ->
            sm.registerListener(magnetometerListener, mag, android.hardware.SensorManager.SENSOR_DELAY_UI, engineHandler)
        }
        /* B5/Т3: акселерометр — «доказательство», что телефон в руках,
           для детектора залипшей fusion-матрицы. */
        accelSensor = sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)
        accelSensor?.let { accel ->
            sm.registerListener(accelListener, accel, android.hardware.SensorManager.SENSOR_DELAY_UI, engineHandler)
        }
        Log.i(TAG, "compass: слушатели зарегистрированы на nav-engine (fusion=${sensor.type}, mag+accel)")
    }

    /** B5/Т2: слушатель магнитометра — норма |B| кормит MagneticHealth.
     *  T114: MagneticHealth снова управляет magneticOk; допуск расширен,
     *  чтобы не отключать курс из-за static bias платы T114. */
    private val magnetometerListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(event: android.hardware.SensorEvent) {
            if (event.sensor.type != android.hardware.Sensor.TYPE_MAGNETIC_FIELD) return
            val v = event.values
            val norm = kotlin.math.sqrt(
                (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).toDouble(),
            )
            lastMagNormUtl = norm
            magneticHealth.update(norm, expectedFieldUtl)
            magneticOk = !magneticHealth.isUnreliable
            /* B6: сырьё cross-check accel+mag — MagneticHealth не трогаем. */
            lastMag[0] = v[0]; lastMag[1] = v[1]; lastMag[2] = v[2]
            haveMag = true
        }

        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) {}
    }

    /**
     * B5/Т3: recovery от залипшей fusion-матрицы (C2: БЕЗ авто-фолбэка на
     * game-сенсор — game-вектор не привязан к северу и врал бы постоянно,
     * тогда как залипание间歇но). Эскалация:
     *  r1 — перерегистрация 9-axis листенера (оживляет HAL на Xiaomi);
     *  r2 — cancel + повторная регистрация через 3 с (свежая подписка).
     * Rate-limit: не чаще FROZEN_RECOVERY_COOLDOWN_MS. game-режим — только
     * явной командой пользователя.
     */
    private fun handleFrozenCompass(nowMs: Long) {
        if (nowMs - frozenRecoveryAtMs < FROZEN_RECOVERY_COOLDOWN_MS) return
        frozenRecoveryAtMs = nowMs
        frozenRecoveryCount++
        val sm = sensorManager ?: return
        val sensor = rotationSensor ?: return
        when (frozenRecoveryCount) {
            1 -> {
                Log.w(TAG, "compass: залипание fusion — recovery r1 (перерегистрация)")
                runCatching {
                    sm.unregisterListener(compassListener)
                    sm.registerListener(
                        compassListener, sensor,
                        android.hardware.SensorManager.SENSOR_DELAY_UI, engineHandler,
                    )
                }.onFailure { Log.w(TAG, "compass: recovery r1 провалился: ${it.message}") }
            }
            2 -> {
                Log.w(TAG, "compass: залипание fusion — recovery r2 (cancel + повторная регистрация)")
                runCatching {
                    sm.unregisterListener(compassListener)
                }
                frozenRecoveryJob?.cancel()
                frozenRecoveryJob = scope.launch {
                    kotlinx.coroutines.delay(FROZEN_RECOVERY_RETRY_MS)
                    runCatching {
                        sm.registerListener(
                            compassListener, sensor,
                            android.hardware.SensorManager.SENSOR_DELAY_UI, engineHandler,
                        )
                    }.onFailure {
                        Log.w(TAG, "compass: recovery r2 провалился: ${it.message}")
                        /* Не оставляем счётчик запертым навсегда: даём следующему
                           frozen-событию попробовать recovery ещё раз. */
                        if (frozenRecoveryCount >= 3) frozenRecoveryCount = 1
                    }
                }
            }
            else -> {
                Log.w(TAG, "compass: залипание fusion продолжается (r$frozenRecoveryCount); game-режим только вручную")
            }
        }
    }

    /** Кэш склонения: пересчёт при смене позиции или раз в 60 с (wall-время). */
    private var declCacheLat: Double? = null
    private var declCacheLon: Double? = null
    private var declValue: Double = 0.0
    private var declComputedAtMs = 0L
    private var lastCompassFeedMs = 0L
    private var lastCompassLogMs = 0L
    private var lastFrameElapsedForGap = 0L

    private fun compassDeclination(): Double {
        val pos = engine.own
        val now = System.currentTimeMillis()
        val stale = now - declComputedAtMs > DECLINATION_REFRESH_MS
        val moved = pos != null && (pos.lat != declCacheLat || pos.lon != declCacheLon)
        if (pos == null) return declValue // фикс пропал — держим последний
        if (!moved && !stale) return declValue
        val gf = runCatching {
            android.hardware.GeomagneticField(
                pos.lat.toFloat(), pos.lon.toFloat(), 0f, now,
            )
        }.getOrNull()
        if (gf != null) {
            declValue = gf.declination.toDouble()
            /* B5/Т2: ожидаемая норма поля — для MagneticHealth (деградация
               магнитометра по данным). Пересчёт тот же: смена позиции/60 с. */
            /* GeomagneticField.fieldStrength возвращает нанотеслы (нТл ≈ 49500),
               а TYPE_MAGNETIC_FIELD отдаёт микротеслы (мкТл ≈ 49.5). Делим на 1000. */
            expectedFieldUtl = gf.fieldStrength.toDouble() / 1000.0
            declCacheLat = pos.lat
            declCacheLon = pos.lon
            declComputedAtMs = now
        }
        return declValue
    }

    fun setCalibration(rssi1m: Double, n: Double) {
        scope.launch {
            engine.calibration.rssi1m = rssi1m
            engine.calibration.n = n
            // G4: модель откалибрована — Δ-тест теперь может блокировать GO_TO.
            engine.calibration.isCalibrated = true
            /* T3.3: ручной ввод — это НЕ измеренный наклон: считаем источник
               FIELD_FIT только если пользователь явно прошёл мастер; здесь
               уровень задан руками, поэтому Δ-тест по такой модели не блокирует. */
            engine.calibration.calibrationSource =
                com.example.loranav.core.RssiCalibration.Source.ONE_TAP
        }
    }

    // ── T3.3: однотап-калибровка «Я в 10 м от маяка, лицом к нему» ──────────

    /**
     * Начать однотап-калибровку (кнопка «Я в 10 м от маяка, лицом к нему»).
     * Пакеты копятся сами в движке; результат применяется автоматически.
     * C3: fire-and-forget — результат через toast() (вызов с main-потока,
     * движок на engine-thread).
     */
    fun beginOneTapCalibration() {
        scope.launch { toast(engine.beginOneTapCalibration()) }
    }

    /** Отменить сбор однотап-калибровки. */
    fun cancelOneTapCalibration() {
        scope.launch {
            engine.cancelOneTapCalibration()
            toast("ОДНОТАП: отменено")
        }
    }

    /** Сколько пакетов уже принято в однотап-калибровке (0 — сбор не идёт). */
    val oneTapCollected: Int get() = engine.oneTapCollected

    /**
     * Мастер калибровки: замер на точке (distM, rssi). После ≥2 разных точек
     * с ≥ MIN_SAMPLES_PER_POINT замерами каждая — МНК-регрессия RSSI–log d
     * и запись (rssi1m, n, σ) в движок.
     * C3: fire-and-forget; результат — toast() с engine-thread.
     */
    fun calibratePoint(distM: Double, rssiDb: Double) {
        scope.launch {
            val p = com.example.loranav.core.RssiCalibrationWizard.Point(distM, rssiDb)
            calPoints += p
            val byDist = calPoints.groupBy { it.distM }
            val ready = byDist.count { it.value.size >= com.example.loranav.core.RssiCalibrationWizard.MIN_SAMPLES_PER_POINT }
            if (ready < 2) {
                toast(
                    "ТОЧКА ${"%.0f".format(distM)} М: ${byDist[distM]?.size ?: 0}/" +
                        "${com.example.loranav.core.RssiCalibrationWizard.MIN_SAMPLES_PER_POINT} — нужно ≥2 разных точек",
                )
                return@launch
            }
            val fit = com.example.loranav.core.RssiCalibrationWizard.fit(calPoints)
            if (fit == null) {
                toast("Недостаточно данных для регрессии")
                return@launch
            }
            if (!fit.plausible) {
                calPoints.clear()
                toast("РЕГРЕССИЯ НЕДОСТОВЕРНА (n=${"%.1f".format(fit.n)}) — сбросьте точки и повторите")
                return@launch
            }
            engine.calibration.rssi1m = fit.rssi1m
            engine.calibration.n = fit.n
            engine.calibration.sigmaR = fit.sigmaR
            // G4: мастер калибровки завершён — Δ-тест теперь валиден.
            engine.calibration.isCalibrated = true
            /* T3.3: единственный источник, которому Δ-тест имеет право блокировать
               GO_TO — FIELD_FIT: здесь измерены и rssi1m, и наклон n, и σ_r
               (регрессия по точкам 10/30/100 м). */
            engine.calibration.calibrationSource =
                com.example.loranav.core.RssiCalibration.Source.FIELD_FIT
            calPoints.clear()
            toast(
                "КАЛИБРОВКА: rssi1m=${"%.1f".format(fit.rssi1m)} дБм, n=${"%.2f".format(fit.n)}, " +
                    "σ=${"%.1f".format(fit.sigmaR)} дБ — сохранено",
            )
        }
    }

    /** Точки текущей сессии калибровки (сбрасываются после fit). */
    private val calPoints = mutableListOf<com.example.loranav.core.RssiCalibrationWizard.Point>()

    fun usbManager(): MeshtasticUsb = usb

    // ── Внутреннее ──────────────────────────────────────────────────────────

    private inline fun runIo(crossinline block: suspend () -> Unit) {
        scope.launch { runCatching { block() }.onFailure { toast("линк: ${it.message}") } }
    }

    // ── T1.6: JSONL-логгер сессии ──────────────────────────────────────────

    /**
     * Открытый файл текущей сессии (filesDir/logs/session-<ts>.jsonl).
     * v5.1 долг: [java.io.Writer] поверх OutputStreamWriter с явной UTF-8
     * (FileWriter кодировал платформенной дефолтной — кириллица ломалась).
     */
    private var logFile: java.io.Writer? = null
    private var logBytes = 0L

    /**
     * Открыть файл текущей сессии + ротация старых (5 МБ × 3).
     * Вызывается из onCreate — пишет даже при выключенном экране.
     * Вся работа с logFile/logBytes ограничена logDispatcher.
     */
    private fun startSessionLog() {
        scope.launch(logDispatcher) {
            startSessionLogOnLogDispatcher()
        }
    }

    /** Выполняется только на [logDispatcher]; не запускать из logDispatcher повторно. */
    private fun startSessionLogOnLogDispatcher() {
        runCatching {
            val dir = File(filesDir, "logs").apply { mkdirs() }
            rotateSessionLogs(dir)
            val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val f = File(dir, "session-$ts.jsonl")
            // v5.1 долг: ЯВНАЯ UTF-8 — иначе кириллица в reject= (дефолтная
            // кодировка FileWriter на части прошивок — ASCII/Latin-1)
            // превращается в кракозябры в полевом логе.
            logFile = OutputStreamWriter(f.outputStream(), StandardCharsets.UTF_8)
            logBytes = f.length()
        }.onFailure { Log.w(TAG, "sessionLog: старт не удался: ${it.message}") }
    }

    /**
     * v5.2 §3: ARROW_TRACE движка → событие "arrow-trace" в полевом .jsonl —
     * все переключения источников стрелки и дельты углов видны без adb.
     * Ставится один раз при создании сервиса.
     */
    private fun armArrowTraceSink() {
        engine.arrowTraceSink = { traceLine -> logSessionEvent("arrow-trace", traceLine) }
    }

    /** Закрыть файл сессии. Вызывается только на [logDispatcher] или из onDestroy. */
    private fun closeSessionLogFile() {
        runCatching { logFile?.flush() }
        runCatching { logFile?.close() }
        logFile = null
    }

    /** Addendum v5.2: Flush buffered session log to disk without closing (for clean-finish on deselect).
     *  Session may resume if a new beacon is selected later. */
    private fun flushSessionLogFile() {
        scope.launch(logDispatcher) {
            runCatching { logFile?.flush() }
                .onFailure { Log.w(TAG, "sessionLog: flush не удался: ${it.message}") }
        }
    }

    /**
     * Ротация: старых файлов больше MAX_FILES — удаляем самые старые.
     * Текущий (только что создаваемый) не трогаем: вызывается ДО его создания.
     */
    private fun rotateSessionLogs(dir: File) {
        val files = dir.listFiles { f -> f.name.startsWith("session-") && f.name.endsWith(".jsonl") }
            ?.sortedBy { it.name } ?: return
        val excess = files.size - (SessionLog.MAX_FILES - 1)
        for (i in 0 until maxOf(0, excess)) files[i].delete()
    }

    /** Записать один пакет (строка JSONL). Буферизованно на Dispatchers.IO. */
    private fun logPacket(sample: com.example.loranav.core.MeshSample) {
        val now = System.currentTimeMillis()
        // v5.3: bestCell снимается ОДИН раз — n и surplus обязаны описывать
        // ту же клетку, что и остальная строка лога.
        val best = engine.hotColdTracker.bestCell(now)
        val snap = SessionLog.Snapshot(
            headingDeg = engine.headingDeg,
            omegaDps = engine.logHeadingOmegaDps,
            ownLat = engine.own?.lat,
            ownLon = engine.own?.lon,
            accM = engine.own?.accuracyM,
            speedMps = engine.own?.speedMps,
            mode = engine.logModeName,
            bearingDeg = engine.logBearingDeg,
            bearingSource = engine.logBearingSource,
            scanPhase = engine.logScanPhaseName,
            binsFilled = engine.scanDebugFilledBins,
            gate = engine.logScanGateName,
            transport = sessionTransport,
            // ── v5.2 §3: полная диагностика regime-слоя на каждого пакете ──
            regime = engine.logRegimeName,
            arrowHold = engine.logArrowHoldName,
            holdAgeMs = engine.logHoldAgeMs,
            compassUntrusted = engine.logCompassUntrusted,
            tiltUntrusted = engine.logTiltUntrusted,
            headingAccuracy = engine.logHeadingAccuracy,
            gradientReliable = engine.logGradientReliable,
            // v5.1 долг: поле называлось hotColdBaseM, но сюда всегда писался
            // УРОВЕНЬ prevMedianDb в дБм — переименовано в hotColdPrevDb.
            hotColdPrevDb = engine.logHotColdBaseM,
            // v5.3: диагностика гейта подтверждённого разворота.
            bestCellN = best?.n,
            bestCellSurplusDb = best?.let { c ->
                engine.state().rssiDb?.let { c.medianSdb - it }
            },
        )
        val line = sessionLog.entry(
            nodeNum = sample.nodeNum.toLong(),
            packetId = sample.packetId,
            rssi = sample.rssiDb,
            snr = sample.snr,
            sDb = engine.rawS,
            hops = sample.hops,
            nowMs = now,
            snap = snap,
            reject = engine.lastSampleRejectReason,
            burst = engine.lastSampleBurstAction,
            hotCold = engine.hotColdTracker.diagSummary(),
        ).let { sessionLog.serialize(it) }
        scope.launch(logDispatcher) {
            runCatching {
                val w = logFile ?: return@runCatching
                w.write(line); w.write("\n")
                logBytes += line.length + 1
                // Рост > MAX_FILE_BYTES — ротация на следующем старте сессии,
                // но обрезаем и текущий: переоткрываем новый файл.
                if (logBytes >= SessionLog.MAX_FILE_BYTES) {
                    w.flush(); w.close(); logFile = null
                    startSessionLogOnLogDispatcher()
                }
            }.onFailure { Log.w(TAG, "sessionLog: запись не удалась: ${it.message}") }
        }
    }

    /**
     * Путь последнего файла лога (для экспорта через FileProvider).
     * null — лог ещё не открыт.
     */
    fun latestLogFile(): File? {
        val dir = File(filesDir, "logs")
        return dir.listFiles { f -> f.name.startsWith("session-") && f.name.endsWith(".jsonl") }
            ?.maxByOrNull { it.name }
    }

    /** A7: момент последнего пуша UI из samples.collect — рейт-лимит коалесцирования. */
    private var lastSamplePushMs = 0L

    /**
     * v5.3 (ДОП-2): момент последнего ЛЮБОГО пакета выбранного узла из
     * samples.collect — ключ троттлинга map-snapshot. НЕ engine.linkLost:
     * resetForNode() (авто-сброс ниже) обнуляет rawSAtMs/linkLost → после
     * авто-сброса интервал вернулся бы к 5 с и двухчасовой хвост остался бы.
     * После авто-сброса пакетов нет вообще → lastAnyPacketMs стареет →
     * троттлинг 30 с живёт.
     */
    @Volatile
    private var lastAnyPacketMs = 0L

    private fun wireFlows() {
        scope.launch {
            link.samples.collect { sample ->
                // ДОП-2: любой пакет выбранного узла обновляет якорь
                // троттлинга map-snapshot (независимо от linkLost).
                if (sample.nodeNum.toLong() == engine.selectedNode) {
                    lastAnyPacketMs = System.currentTimeMillis()
                }
                engine.onSample(sample)
                // T1.6: JSONL — только пакеты выбранного маяка; сырые поля
                // пакета + снимок контекста движка. Пишется и при выключенном
                // экране (FGS живёт — запись внутри launch(IO)).
                if (sample.nodeNum.toLong() == engine.selectedNode) logPacket(sample)
                /* A7: коалесцирование pushUiState. В сети ~60 узлов — пакеты
                   идут пачками; полный onState с JSON узлов на КАЖДЫЙ пакет —
                   лишняя нагрузка и на main, и на JS (каждый onState — это
                   evaluateJavascript с полным деревом). Пушим значимое:
                   пакет выбранного маяка СРАЗУ (его уровень нужен на ходу),
                   остальное — не чаще раза в 500 мс. Свежесть списков узлов
                   обеспечивают onlineNodes/allNodes-коллекторы ниже. */
                val nowMs = System.currentTimeMillis()
                if (sample.nodeNum.toLong() == engine.selectedNode ||
                    nowMs - lastSamplePushMs >= UI_PUSH_MIN_INTERVAL_MS
                ) {
                    lastSamplePushMs = nowMs
                    pushUiState()
                }
            }
        }
        scope.launch {
            link.onlineNodes.collect { nodes ->
                pushUiState(nodes = nodes)
            }
        }
        scope.launch {
            link.allNodes.collect { pushUiState(nodesTotal = it.size) }
        }
        scope.launch {
            // Напрямую: имя пеленгатора должно сбрасываться в null при disconnect,
            // а pushUiState(...) с null-аргументом сохраняет прежнее значение.
            // ownNode != null — признак синхронизации с mesh: SDK прошёл handshake
            // и получил узел из node-db пеленгатора.
            link.ownNode.collect { own ->
                // v5.8.2 WP-5: ownNode при живом линке — факт связи; hardLock
                // один Log.w на эпизод (только на переходе false→true).
                if (own != null && link.status.value is LinkManager.Status.Connected && !hardLock) {
                    hardLock = true
                    Log.w(TAG, "transport: hardLock by ownNode (status Connected)")
                }
                _uiState.value = _uiState.value.copy(
                    ownNodeName = own?.displayName,
                    ble = _uiState.value.ble.copy(synced = own != null),
                )
            }
        }
        scope.launch {
            link.status.collect { st ->
                // Типизированный BLE-статус: метка «BLE …» = линк до станции-пеленгатора,
                // «USB …» — проводной; всё остальное = нет BLE.
                val label = (st as? LinkManager.Status.Connected)?.label
                val isBle = label != null && label.startsWith("BLE")
                val statusLabel = when (st) {
                    is LinkManager.Status.Connected -> st.label
                    is LinkManager.Status.Connecting -> st.label
                    else -> null
                }
                val transport = when {
                    statusLabel?.startsWith("BLE") == true -> "BLE"
                    statusLabel?.startsWith("USB") == true -> "USB"
                    st is LinkManager.Status.Disconnected -> null
                    else -> sessionTransport
                }
                sessionTransport = transport
                engine.rxLatencyOffsetMs = when (sessionTransport) {
                    "BLE" -> NavigatorEngine.RX_LATENCY_BLE_MS
                    "USB" -> NavigatorEngine.RX_LATENCY_USB_MS
                    else -> 0L
                }
                /* v5.8 ч.2: hard-lock — первый факт связи с узлом (ownNode != null)
                   после Connected делает транспорт «своим»: автоподключение и
                   второй транспорт не должны уводить оператора. Снимается в
                   disconnect() и по исчерпании retry. Лок нового транспорта при
                   атомарном switch ставится ЗДЕСЬ (по факту Connected), а не
                   сразу после вызова connect(). */
                when (st) {
                    is LinkManager.Status.Connected -> {
                        val connectedTransport = when {
                            label?.startsWith("USB") == true -> TransportPolicy.Transport.USB
                            label?.startsWith("BLE") == true -> TransportPolicy.Transport.BLE
                            else -> manualLock
                        }
                        manualLock = connectedTransport
                        usbRetryCount = 0
                        if (link.ownNode.value != null) hardLock = true
                    }
                    is LinkManager.Status.Disconnected -> {
                        /* v5.8.1 2.5: retry при ЛЮБОМ локе (hard и soft) —
                           иначе мягкий лок при неудачном коннекте вечен:
                           hardLock так и не ставится, retry не стартует.
                           v5.8.2 WP-5: retry только если транспорт ещё
                           достижим — BLE всегда (findBondedRadio решит),
                           USB только при живых кандидатах в enum. */
                        if (!switchInProgress && manualLock != null &&
                            usbRetryCount < TransportPolicy.MAX_RETRY_SAME &&
                            (manualLock == TransportPolicy.Transport.BLE ||
                                currentUsbCandidates().isNotEmpty())
                        ) {
                            retrySameTransport()
                        }
                    }
                    else -> Unit
                }
                /* G7: при переходе в Connected перезапускаем пинг-петлю выбранного
                   узла — она могла умереть при реконнекте: позиции не приходят,
                   а ручной «Обновить» пользователь может не знать. */
                if (st is LinkManager.Status.Connected) {
                    engine.selectedNode?.let { sel ->
                        Log.w(TAG, "go_to: Connected — перезапуск пинг-петли узла $sel (реконнект)")
                        link.startPingLoop(sel)
                    }
                }
                pushUiState(
                    connection = st.toString(),
                    usbConnected = st is LinkManager.Status.Connected &&
                        label?.startsWith("USB ") == true,
                    ble = BleConn(
                        connected = isBle,
                        label = label?.takeIf { isBle }?.removePrefix("BLE")?.trim()?.ifEmpty { null },
                        // Синхронизация с mesh: ownNode мог прийти ДО статуса
                        // Connected (handshake до перехода в Connected) — тогда
                        // не затираем; иначе ownNode-коллбек выставит synced=true
                        synced = link.ownNode.value != null,
                    ),
                )
            }
        }
    }

    private fun startTicker() {
        tickerJob = scope.launch {
            while (true) {
                /* v5.8.2 WP-3: watchdog пропущенного DETACH — бродкаст
                   ACTION_USB_DEVICE_DETACHED может потеряться; USB-сессия
                   без кандидатов в enum → тот же handleUsbDetach. Идемпотентен:
                   после первого срабатывания локи сняты, повторные тики
                   отфильтрованы guard'ом в handleUsbDetach. */
                val labelUsb = (link.status.value as? LinkManager.Status.Connected)
                    ?.label?.startsWith("USB ") == true
                if ((sessionTransport == "USB" || labelUsb) && currentUsbCandidates().isEmpty()) {
                    handleUsbDetach("watchdog", "watchdog")
                }
                engine.tick()
                /* G7: watchdog опроса позиции — если маяк выбран, линк подключен,
                   позиции когда-то приходили, но молчат дольше POSITION_WATCHDOG_MS:
                   пинг-петля могла умереть — перезапускаем (период пинга НЕ меняем). */
                val sel = engine.selectedNode
                if (sel != null && link.status.value is LinkManager.Status.Connected &&
                    engine.lastPositionRxMs > 0 &&
                    System.currentTimeMillis() - engine.lastPositionRxMs > POSITION_WATCHDOG_MS
                ) {
                    Log.w(
                        TAG,
                        "go_to: позиция не приходила " +
                            "${(System.currentTimeMillis() - engine.lastPositionRxMs) / 1000} с — " +
                            "перезапуск пинг-петли узла $sel",
                    )
                    link.startPingLoop(sel)
                }
                /* T2.1: темп пинга — АДАПТИВНЫЙ: во время скана движок просит
                   8 с (desiredPingPeriodMs), вне скана — 12 с. Решение о 8 с
                   дополнительно гейтится в LinkManager: EU_868 (869.4–869.65
                   МГц, duty ≥ 10%) + часовой бюджет TX ≤ 0.8·лимит. Откат на
                   12 с на всех выходах (finish/abort/cancel/resetForNode/
                   disconnect) автоматический: фаза скана перестаёт быть
                   RUNNING → следующий тик перезапускает петлю с 12 с. */
                applyPingCadence(sel)
                /* v5.3 (долг v5.1): АВТО-СБРОС сессии. CLOSE/FOUND при 300 с
                   тишины — режим мертва (маяк либо ушёл, либо выключен): не
                   держим пользователя в «ЦЕЛЬ РЯДОМ» без данных. Сброс =
                   selectNode(null) + событие в лог. GPS и BLE НЕ трогаем
                   (inвариант v5.3: они живут до onDestroy). */
                if (sel != null &&
                    !engine.scanRunningNow &&
                    engine.logModeName in listOf("CLOSE", "FOUND") &&
                    (engine.rssiAgeMs ?: 0L) > SESSION_AUTO_RESET_AGE_MS
                ) {
                    Log.w(TAG, "session: авто-сброс маяка $sel — ${engine.logModeName} при тишине >300 с")
                    logSessionEvent("session-auto-reset", "mode=${engine.logModeName} ageMs=${engine.rssiAgeMs}")
                    selectNode(null)
                }
                /* v5.7: independent GPS re-registration watchdog. A live
                   subscription with no fix for >90 s is restarted, but a repeat
                   within 60 s is suppressed. This deliberately does not depend
                   on whether a beacon is selected. */
                val nowMs = System.currentTimeMillis()
                if (SpatialLocator.shouldReregisterGps(
                        gpsStarted, engine.lastOwnFixMs, nowMs, lastReregMs
                    )
                ) {
                    Log.w(TAG, "gps: re-register watchdog — last fix is stale")
                    stopGps()
                    startGps()
                    lastReregMs = nowMs
                    logSessionEvent("gps-reregister")
                }
                /* v5.3: GPS self-heal — if beacon selected and GPS subscription died
                   (e.g. provider toggle, FGS type downgrade), restart it. Rate-limited
                   via gpsSelfHealLogMs to avoid log spam. This was the root cause of
                   session-20261226-190542: GPS stopped on deselect and never restarted. */
                if (sel != null && !gpsStarted && currentLocOk()) {
                    val now = System.currentTimeMillis()
                    if (now - gpsSelfHealLogMs > GPS_SELF_HEAL_LOG_INTERVAL_MS) {
                        gpsSelfHealLogMs = now
                        Log.w(TAG, "gps: self-heal — beacon selected but GPS not running, restarting")
                    }
                    startGps()
                }
                /* v5.3: GPS STALE_FIX transition — if subscription is alive but no fix
                   for >45s, transition to STALE_FIX. Back to OK on any new fix (handled
                   in the LocationListener). This gives the user honest feedback when
                   GPS stops working (e.g. indoors, tunnel, device throttled). */
                if (gpsState == GpsState.OK && engine.lastOwnFixMs > 0) {
                    val ageMs = System.currentTimeMillis() - engine.lastOwnFixMs
                    if (ageMs > OWN_FIX_MAX_AGE_MS) {
                        gpsState = GpsState.STALE_FIX
                        Log.w(TAG, "gps: state OK -> STALE_FIX (age=${ageMs / 1000}s)")
                    }
                }
                /* T3.3.3: сонификация — дёргаем из ТЕМ ЖЕ тика 1 Гц (второй
                   таймер не заводим): выбор паттерна и частоты — чистый
                   core/Sonifier, здесь только исполнение. */
                updateSonifier()
                pushUiState()
                delay(1000)
            }
        }
    }

    /**
     * T2.1: применяем желаемый темп пинга движка. Если период изменился
     * (старт/финиш/abort скана, disconnect) — перезапускаем пинг-петлю
     * с новым решением. Решение «8 с vs 12 с» дополнительно гейтится
     * LinkManager (регион EU_868 + часовой бюджет TX); здесь только
     * синхронизация цикла с фазой скана.
     */
    private var currentPingPeriodMs = LinkManager.PING_PERIOD_S * 1000L

    private fun applyPingCadence(sel: Long?) {
        if (sel == null) return
        val desired = engine.desiredPingPeriodMs()
        if (desired == currentPingPeriodMs) return
        currentPingPeriodMs = desired
        Log.d(TAG, "ping cadence: ${desired / 1000} с (scanRunning=${engine.scanRunningNow})")
        link.startPingLoop(sel)
    }

    /* ── T3.3.3: исполнение сонификации (тонкая прослойка над core/Sonifier) ──
       Вся логика «какой паттерн/частота» — в чистом Sonifier; здесь только
       озвучка. Вызывается из тикера 1 Гц (startTicker), отдельного таймера нет. */
    private fun updateSonifier() {
        /* Задача A: вход в потерю связи — однократный двойной гудок+вибро
           и событие link-lost в JSONL-лог сессии. Дальше паттерн —
           «нет сигнала» (NavState.rssiDb == null при linkLost →
           Sonifier.patternFor сам выбирает редкий одиночный гудок). */
        val lostNow = engine.linkLost
        if (lostNow && !prevLinkLost) {
            logSessionEvent("link-lost")
            if (sonifierEnabled) playLinkLostAlert()
        }
        prevLinkLost = lostNow
        /* Scan360 DONE hygiene: сводка прогона (gate/φ/контраст/бины) —
           однократная запись в SessionLog тиком 1 Гц (движок обнуляет её
           после выдачи; заголовок строки уже содержит "scan-done;"). */
        engine.consumeScanDoneSummary()?.let { summary ->
            logSessionEvent(summary)
        }
        if (!sonifierEnabled) return
        val nav = engine.state()
        /* Вход: сглаженный S (NavState.rssiDb = smoothedRssi). Для сонификации
           сглаженное УМЕСТНО — тон обязан быть плавным, тремор пакетного
           уровня звучал бы как треск. Запрет ТЗ на smoothedRssi касается
           градиента/Δ-теста/кросс-валидации — сонификация туда не входит. */
        val sDb = nav.rssiDb
        // «Добраны ли бины»: покрывает ли окно скана ≥ bootstrapMinBins (5/8).
        val binsFilled = nav.scanFilledBins
        val binsTotal = if (nav.scanBinsTotal > 0) nav.scanBinsTotal else 8
        val key = Sonifier.stateKey(nav.mode, sDb, engine.scanRunningNow, binsFilled, binsTotal)
        val now = System.currentTimeMillis()
        if (key != lastPlayedState) {
            // Состояние сменилось — паттерн начинается с нуля.
            lastPlayedState = key
            patternStep = 0
            lastPlayMs = 0L
            return
        }
        val pattern = Sonifier.patternFor(nav.mode, sDb, engine.scanRunningNow, binsFilled, binsTotal)
        if (pattern.repeats <= 0) {
            // Треккинг (repeats=0): непрерывный тон с частотой ∝ S.
            val hz = sDb?.let { Sonifier.frequencyHz(it) } ?: return
            runCatching { toneGen?.startTone(hz, pattern.durationMs.toInt()) }
            lastPlayMs = now
            return
        }
        // Паттерны с серией: шаг ≈ 1 тик (тик 1 Гц, интервалы кратны 1 с).
        val slotMs = if (pattern.intervalMs >= 1000L) pattern.intervalMs else 1000L
        if (now - lastPlayMs < slotMs) return
        if (patternStep >= pattern.repeats) {
            // Серия отыграна — ждём интервал и повторяем цикл.
            lastPlayMs = now
            patternStep = 0
            return
        }
        val hz = sDb?.let { Sonifier.frequencyHz(it) } ?: 440
        runCatching {
            toneGen?.startTone(hz, pattern.durationMs.toInt())
            if (pattern.vibrate) {
                vibrator?.let { v ->
                    if (v.hasVibrator()) {
                        v.vibrate(
                            VibrationEffect.createOneShot(
                                pattern.durationMs,
                                VibrationEffect.DEFAULT_AMPLITUDE,
                            ),
                        )
                    }
                }
            }
        }
        patternStep++
        lastPlayMs = now
    }

    /**
     * Задача A: однократный двойной гудок + вибро на вход в потерю связи.
     * Отличается от фонового паттерна «нет сигнала» (один гудок раз в 10 с):
     * это событие-фrontier, пользователь на ходу должен заметить сразу.
     */
    private fun playLinkLostAlert() {
        runCatching {
            toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 200)
            engineHandler.postDelayed({
                runCatching { toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP, 200) }
            }, 350L)
            vibrator?.takeIf { it.hasVibrator() }?.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 180, 120, 180), -1),
            )
        }
    }

    /**
     * Задача A: ключевое событие (link-lost и т.п.) в JSONL-лог сессии —
     * та же сериализация, что и у пакетов (Dispatchers.IO, буферизованно).
     */
    private fun logSessionEvent(event: String, detail: String? = null) {
        val line = sessionLog.serialize(
            SessionLog.Entry(
                tMs = System.currentTimeMillis(),
                nodeNum = engine.selectedNode,
                mode = engine.logModeName,
                bearingDeg = engine.logBearingDeg,
                bearingSource = engine.logBearingSource,
                event = event,
                transport = sessionTransport,
                // v5.2 §3: payload события (ARROW_TRACE-строка) — отдельное
                // поле trace; у остальных событий detail == null и поле
                // не сериализуется.
                trace = detail,
            ),
        )
        scope.launch(logDispatcher) {
            runCatching {
                val w = logFile ?: return@runCatching
                w.write(line); w.write("\n")
                logBytes += line.length + 1
            }.onFailure { Log.w(TAG, "sessionLog: событие не записано: ${it.message}") }
        }
    }

    private fun pushUiState(
        connection: String? = null,
        nodes: List<MeshNode>? = null,
        nodesTotal: Int? = null,
        ownPosFix: OwnFix? = null,
        ble: BleConn? = null,
        usbConnected: Boolean? = null,
    ) {
        val cur = _uiState.value
        _uiState.value = cur.copy(
            connection = connection ?: cur.connection,
            nav = engine.state(),
            nodes = nodes ?: cur.nodes,
            nodesTotal = nodesTotal ?: cur.nodesTotal,
            heading = engine.headingDeg,
            selected = engine.selectedNode,
            ownPosFix = ownPosFix ?: cur.ownPosFix,
            ble = ble ?: cur.ble,
            // v5.8.2 WP-4: live-fallback из статуса — тикер 1 Гц самоизлечивает
            // индикацию, если пуш коллектора статуса пропущен. Коллектор
            // статуса остаётся приоритетным писателем (он передаёт явное значение).
            usbConnected = usbConnected ?:
                ((link.status.value as? LinkManager.Status.Connected)?.label?.startsWith("USB ") == true),
            // H: диагностика GPS и счётчик точек ходьбы — пересчитываются на
            // каждом пуше (тик 1 Гц), чтобы полевой тест видел, где затык.
            gpsDiag = gpsDiagnosticText(),
            spatialPoints = engine.spatialLogSize,
            // B4: хват компаса для UI — режим/ось/|R[8]|/переход (панель 04).
            gripMode = when (axisHold.gripOverride) {
                true -> "flat"
                false -> "chest"
                null -> "auto"
            },
            gripFlat = axisHold.flatAxis,
            gripAbsR8 = lastAbsR8,
            gripTransition = System.currentTimeMillis() < gripTransitionUntilMs,
        )
        // R7: снимок картового модуля в JSONL + logcat (рейт-лимит 5 с —
        // не на каждый кадр; полевое воспроизведение D1–D5 читается из лога
        // без chrome://inspect).
        maybeLogMapSnapshot()
    }

    /** R7: рейт-лимит снимков картового модуля, мс. */
    private var lastMapSnapshotMs = 0L

    /** v5.3: интервал map-snapshot при молчании эфира (linkLost / авто-сброс), мс. */
    private val MAP_SNAPSHOT_IDLE_INTERVAL_MS = 30_000L

    /** v5.3: авто-сброс маяка после 300 с тишины в CLOSE/FOUND. */
    private val SESSION_AUTO_RESET_AGE_MS = 300_000L

    /**
     * R7: JSONL-снимок {t, plotApprox, ownPos+age, target, targetValid,
     * deltaFailStreak, regionSource}. Нативный аналог plotCenter = ownDisplay:
     * центр участка = своя позиция (R2-фикс); при РУЧНОМ выборе региона
     * (#mregion в bridge.js) центр ≠ своя позиция — поле названо plotApprox,
     * аппроксимация намеренная (см. SessionLog.Entry.mapSnapshot).
     */
    private fun maybeLogMapSnapshot() {
        val now = System.currentTimeMillis()
        /* v5.3 (ДОП-2): троттлинг 30 с при потере связи ИЛИ после авто-сброса
           (пакетов нет — lastAnyPacketMs стареет дольше LINK_LOST_MS).
           Ключ НЕ engine.linkLost: resetForNode() обнуляет linkLost сразу
           после авто-сброса, и интервал вернулся бы к 5 с. */
        val idle = engine.linkLost ||
            (lastAnyPacketMs > 0L && now - lastAnyPacketMs > NavigatorEngine.LINK_LOST_MS)
        val interval = if (idle) MAP_SNAPSHOT_IDLE_INTERVAL_MS else 5_000L
        if (now - lastMapSnapshotMs < interval) return
        lastMapSnapshotMs = now
        val st = engine.state()
        val own = engine.ownDisplay
        val target = st.targetLat
        val targetLon = st.targetLon
        val regionSrc = st.region?.source ?: "none"
        val snap = buildString {
            append("plotApprox=")
            if (own != null) append("${"%.5f".format(own.lat)},${"%.5f".format(own.lon)}") else append("null")
            append(";own=")
            if (own != null) append("${"%.5f".format(own.lat)},${"%.5f".format(own.lon)},age=${(now - engine.lastOwnFixMs) / 1000}s") else append("null")
            append(";target=")
            if (target != null && targetLon != null) append("${"%.5f".format(target)},${"%.5f".format(targetLon)}") else append("null")
            append(",valid=").append(if (target != null) "true" else "false")
            append(";streak=").append(engine.diagDeltaFailStreak)
            engine.diagDeltaRejectReason?.let { append(";reject=").append(it) }
            append(";region=").append(regionSrc)
        }
        Log.i(TAG, "MAP-SNAPSHOT $snap")
        val entry = SessionLog.Entry(
            tMs = now,
            event = "map-snapshot",
            mapSnapshot = snap,
            transport = sessionTransport,
        )
        val line = sessionLog.serialize(entry)
        scope.launch(logDispatcher) {
            runCatching {
                val w = logFile ?: return@runCatching
                w.write(line); w.write("\n")
                logBytes += line.length + 1
            }.onFailure { Log.w(TAG, "sessionLog: map-snapshot не записан: ${it.message}") }
        }
    }

    /** GPS-листENER уже зарегистрирован — повторные попытки не нужны. */
    private var gpsStarted = false

    /** v5.7: last independent GPS re-registration, for the 60 s cooldown. */
    private var lastReregMs = 0L

    /** v5.3: Rate-limit for GPS self-heal log in ticker (avoid spam). */
    @Volatile
    private var gpsSelfHealLogMs = 0L

    /** Повторная попытка GPS, пока разрешение не выдано (см. startGps). */
    private var gpsRetryJob: Job? = null

    /**
     * Состояние GPS-подписки для UI/диагностики (H): по полевому тесту было
     * не отличить «нет разрешения» / «подписка есть, но провайдер выключен» /
     * «подписка есть, но фиксов не было N с» — стрелка просто прыгала.
     */
    enum class GpsState {
        /** Разрешения нет — фиксов не будет, пока пользователь не выдаст. */
        NO_PERMISSION,

        /** Геолокация выключена в настройках телефона (MODE_LOCATION_OFF). */
        PROVIDERS_OFF,

        /** Подписка зарегистрирована, но фиксов ещё не приходило. */
        SUBSCRIBED_NO_FIX,

        /** Фиксы приходят (хотя бы один за сеанс). */
        OK,
        
        /** v5.3: Subscription alive but no fix for >45s (stale own). Back to OK on new fix. */
        STALE_FIX,
    }

    /** Текущее состояние GPS-подписки — читается тикером и пушится в UI. */
    @Volatile
    private var gpsState: GpsState = GpsState.SUBSCRIBED_NO_FIX

    /** Подписка хоть на одном провайдере реально зарегистрирована. */
    private var gpsSubscribed: Boolean = false

    /** Проваленные провайдеры при последней попытке — для строки диагностики. */
    private var gpsFailedProviders: String = ""

    /**
     * Подписка на GPS. Если разрешения ещё нет — НЕ выходим молча: стартуем
     * retry-цикл, т.к. разрешение обычно выдаётся уже после старта сервиса
     * (диалог в MainActivity). Без этого GPS не запрашивался вообще весь
     * сеанс, пока сервис жив («GPS не запрашивается при поиске без координат»).
     */
    private fun startGps() {
        if (gpsStarted) return
        // E: тип FGS апгрейдим ДО подписки. На Android 14+ FGS без типа
        // location (или с type=0, если extra пришёл false) не даёт
        // requestLocationUpdates — сервис «висит в foreground», а фиксов нет.
        if (currentLocOk() && !currentBtOk()) {
            runCatching { startForegroundCompatInternal(btOk = false, locOk = true) }
                .onFailure { Log.w(TAG, "gps: апгрейд FGS на location провалился: ${it.message}") }
        }
        if (!currentLocOk()) {
            gpsState = GpsState.NO_PERMISSION
            gpsRetryJob?.cancel()
            gpsRetryJob = scope.launch {
                var retryDelay = GPS_RETRY_MS
                while (!gpsStarted) {
                    delay(retryDelay)
                    if (ContextCompat.checkSelfPermission(
                            this@NavigatorService, Manifest.permission.ACCESS_FINE_LOCATION
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        startGps()
                        return@launch
                    }
                    // Exponential backoff: 5s -> 10s -> 20s -> 30s cap
                    retryDelay = (retryDelay * 2).coerceAtMost(30_000L)
                }
            }
            // E: явная причина вместо молчаливого вечного retry — COARSE-only
            // тоже сюда попадает: точный фикс (FINE) для навигации обязателен.
            Log.w(
                TAG,
                "gps: нет разрешения ACCESS_FINE_LOCATION (coarse=" +
                    "${ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED}" +
                    ") — GNSS-фиксов не будет; повтор через ${GPS_RETRY_MS / 1000} с",
            )
            return
        }
        gpsStarted = true
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            // Провайденного LocationManager не «лечим» флагом gpsStarted —
            // разрешаем повторную попытку (провайдер мог появиться позже).
            gpsStarted = false
            Log.w(TAG, "gps: LocationManager недоступен — повтор через ${GPS_RETRY_MS / 1000} с")
            scheduleGpsRetry()
            return
        }
        // H: геолокация выключена в настройках телефона — requestLocationUpdates
        // бросит IllegalArgumentException на ОБЕИХ провайдерах, а причина была
        // не видна. Гасим подписку сразу и говорим это пользователю.
        val gpsOn = runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(true)
        val netOn = runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(true)
        if (!gpsOn && !netOn) {
            gpsState = GpsState.PROVIDERS_OFF
            gpsStarted = false
            Log.w(TAG, "gps: геолокация телефона ВЫКЛЮЧЕНА (GPS=$gpsOn, network=$netOn) — подписка отложена")
            toast("Геолокация выключена — включите GPS для поиска маяка")
            scheduleGpsRetry()
            return
        }
        locationManager = lm
        val listener = LocationListener { loc ->
            // H: первый фикс переводит диагностику из «подписка без фиксов» в OK.
            gpsState = GpsState.OK
            engine.onOwnFix(
                OwnFix(
                    lat = loc.latitude,
                    lon = loc.longitude,
                    accuracyM = loc.accuracy,
                    speedMps = if (loc.hasSpeed()) loc.speed else 0f,
                    tsMs = loc.time,
                    courseDeg = if (loc.hasBearing() && loc.speed >= 0.5f) loc.bearing else null,
                )
            )
            // «Моя позиция» в UI — только GPS/A-GPS телефона; грубый cell/Wi-Fi
            // фикс показывается как есть (engine.ownDisplay), в навигацию не идёт
            pushUiState(ownPosFix = engine.ownDisplay)
        }
        gpsListener = listener
        /* Подписки по отдельности и с логом: раньше обе обёрнуты в один
           runCatching, который МОЛЧА глотал исключение — при отказе (тип FGS
           без FOREGROUND_SERVICE_LOCATION, отозванное разрешение, провайдер
           выключен в настройках) gpsStarted оставался true, повторной попытки
           не было, и координаты не запрашивались весь сеанс. */
        var subscribed = false
        val failed = ArrayList<String>()
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            val minTime = if (provider == LocationManager.GPS_PROVIDER) 1_000L else 2_000L
            val minDist = if (provider == LocationManager.GPS_PROVIDER) 0f else 10f
            try {
                @Suppress("DEPRECATION")
                // C3: GPS-колбэки доставляем НА engineHandler — engine.onOwnFix
                // мутит движок, а он живёт на engine-thread (инвариант C).
                lm.requestLocationUpdates(provider, minTime, minDist, listener, engineHandler.looper)
                subscribed = true
                Log.i(TAG, "gps: подписка GPS_PROVIDER ok ($provider)")
            } catch (t: Throwable) {
                // provider выключен в настройках — не фатально, пробуем следующий.
                failed += provider
                Log.w(TAG, "gps: подписка $provider провалена: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        gpsSubscribed = subscribed
        gpsFailedProviders = failed.joinToString(",")
        gpsState = if (subscribed) GpsState.SUBSCRIBED_NO_FIX else GpsState.PROVIDERS_OFF
        if (!subscribed) {
            // Ни один провайдер не подписался: снимаем флаг и повторяем,
            // вместо вечного молчания «координаты не запрашиваются».
            gpsListener = null
            locationManager = null
            gpsStarted = false
            scheduleGpsRetry()
            return
        }
        // Есть и мгновенный фикс из кэша — не ждаём первого обновления (до минут
        // в помещении): пассивному сбору нужна точка привязки сразу.
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                @Suppress("DEPRECATION")
                // getLastKnownLocation — мгновенный снимок; колбэк зовём на
                // engineHandler, чтобы onOwnFix остался на потоке движка.
                lm.getLastKnownLocation(provider)?.let { l ->
                    engineHandler.post { listener.onLocationChanged(l) }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** Повторная попытка GPS-подписки (провал провайдера/разрешения/FGS-типа). */
    private fun scheduleGpsRetry() {
        if (gpsRetryJob?.isActive == true) return
        gpsRetryJob = scope.launch {
            delay(GPS_RETRY_MS)
            startGps()
        }
    }

    /**
     * H: человекочитаемое состояние GPS-подписки для UI (строка диагностики):
     * «нет разрешения» / «провайдер выключен» / «подписка ок, фиксов нет N с» /
     * «фиксы приходят». По полевому тесту без неё было не отличить провал
     * подписки от того, что «точки просто не накапливаются».
     */
    fun gpsDiagnosticText(): String = when (gpsState) {
        GpsState.NO_PERMISSION -> "GPS: нет разрешения (нужно ТОЧНОЕ местоположение)"
        GpsState.PROVIDERS_OFF -> "GPS: геолокация телефона выключена" +
            (gpsFailedProviders.takeIf { it.isNotEmpty() }?.let { " (провалились: $it)" } ?: "")
        GpsState.SUBSCRIBED_NO_FIX -> {
            val ageS = if (engine.lastOwnFixMs > 0) {
                (System.currentTimeMillis() - engine.lastOwnFixMs) / 1000
            } else null
            "GPS: подписка ok, фиксов нет" + (ageS?.let { " (последний $it с назад)" } ?: "")
        }
        GpsState.OK -> "GPS: фиксы приходят"
        GpsState.STALE_FIX -> {
            val ageS = (System.currentTimeMillis() - engine.lastOwnFixMs) / 1000
            val suffix = SpatialLocator.staleFixSuffix(
                selected = engine.selectedNode != null,
                accM = engine.own?.accuracyM,
                points = engine.spatialLogSize,
            )
            "GPS: фиксы устарели $ageS с — подписка жива? выйдите на открытоe место$suffix"
        }
    }

    private fun stopGps() {
        gpsStarted = false
        gpsSubscribed = false
        gpsRetryJob?.cancel()
        gpsRetryJob = null
        gpsListener?.let { runCatching { locationManager?.removeUpdates(it) } }
        gpsListener = null
        locationManager = null
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Навигация поиска",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private fun startForegroundCompatInternal(btOk: Boolean = true, locOk: Boolean = true) {
        val notif: Notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("LoRa Navigator")
            .setContentText("Поиск маяка…")
            .setOngoing(true)
            .build()
        // Тип FGS строго по выданным разрешениям: connectedDevice без
        // BLUETOOTH_CONNECT кидает SecurityException, а пропущенный
        // startForeground() — ForegroundServiceDidNotStartInTimeException.
        var type = 0
        if (btOk) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (locOk) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) type = 0
        ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
    }

    private fun toast(msg: String) {
        /* C3: toast зовётся и с engine-thread (скан BLE, grip, FGS-ошибки) —
           Toast обязан показываться с main-looper. */
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        }
    }

    /**
     * C3: слепой режим («ПОИСК БЕЗ КООРДИНАТ») — единственная точка входа
     * для мутации engine.blindMode с main-потока Activity. Раньше Bridge
     * дёргал svc.engine.setBlindMode напрямую с main — гонка с engine-thread.
     * @param arg пустой — toggle; "1"/"true"/"0"/"false" — явная установка.
     */
    fun toggleBlindMode(arg: String) {
        scope.launch {
            val on = if (arg.isBlank()) !engine.blindMode else arg == "1" || arg == "true"
            engine.setBlindMode(on)
            Log.d(TAG, "🧭 blindToggle -> $on")
            toast(if (on) "Поиск без координат: ВКЛ" else "Поиск без координат: ВЫКЛ")
        }
    }

    companion object {
        /** Extra: выдан ли BLUETOOTH_CONNECT/SCAN — определяет тип FGS. */
        const val EXTRA_FGS_BT = "fgs_bt"

        /** Extra: выдана ли геолокация — определяет тип FGS. */
        const val EXTRA_FGS_LOCATION = "fgs_location"

        private const val CHANNEL_ID = "nav_channel"
        private const val NOTIF_ID = 1

        /** Пауза между попытками автоподключения, когда спаренных станций нет в эфире. */
        private const val AUTOCONNECT_RETRY_MS = 15_000L

        /** Окно скана в поиске рекламы спаренной станции. */
        private const val BONDED_SCAN_WINDOW_MS = 12_000L

        /** Сколько пустых скан-окон подряд → сообщение «узел, вероятно, занят другой сборкой». */
        private const val SILENT_NODE_WARN_WINDOWS = 3

        /** Пауза повторной попытки GPS до выдачи разрешения. */
        private const val GPS_RETRY_MS = 5_000L

        /** v5.3: Rate-limit for GPS self-heal log (one per 30s to avoid spam). */
        private const val GPS_SELF_HEAL_LOG_INTERVAL_MS = 30_000L

        /** v5.3: Own-fix expiry threshold — GPS subscription alive but no fix for >45s → STALE_FIX. */
        private const val OWN_FIX_MAX_AGE_MS = 45_000L

        /** G7: позиция маяка молчит дольше — перезапуск пинг-петли. */
        private const val POSITION_WATCHDOG_MS = 45_000L

        /** T3.3.3: громкость тонов 0..100 — улица/ветер, нужна максимальная слышимость. */
        private const val TONE_VOLUME_PERCENT = 100

        /** A7: минимальный интервал пуша UI из потока пакетов (коалесцирование), мс. */
        private const val UI_PUSH_MIN_INTERVAL_MS = 500L

        /** C2: минимальный интервал кадра компаса в движок (≈15 Гц), мс. */
        private const val HEADING_MIN_INTERVAL_MS = 66L

        /** C2: рейт-лимит строки лога компаса, мс. */
        private const val COMPASS_LOG_INTERVAL_MS = 2_000L

        /** C2: зазор событий сенсора дольше — лог «compass-gap», мс. */
        private const val COMPASS_GAP_LOG_MS = 500L

        /** B4/B6: не используется — ось зафиксирована (+Y), бейдж перехода отключён. */
        @Suppress("unused")
        private const val GRIP_TRANSITION_MS = 2_000L

        /** C2: возраст кэша магнитного склонения до пересчёта, мс. */
        private const val DECLINATION_REFRESH_MS = 60_000L

        /** B5/Т3: rate-limit recovery от залипания fusion, мс. */
        private const val FROZEN_RECOVERY_COOLDOWN_MS = 30_000L

        /** B5/Т3: задержка повторной регистрации в recovery r2, мс. */
        private const val FROZEN_RECOVERY_RETRY_MS = 3_000L
    }
}