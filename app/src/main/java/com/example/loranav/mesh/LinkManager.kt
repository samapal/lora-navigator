package com.example.loranav.mesh

import android.util.Log
import com.example.loranav.core.MeshNode
import com.example.loranav.core.MeshSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.meshtastic.proto.AdminMessage
import org.meshtastic.proto.Config
import org.meshtastic.sdk.ChannelIndex
import org.meshtastic.sdk.ConnectionState
import org.meshtastic.sdk.InMemoryStorageProvider
import org.meshtastic.sdk.LoRaRegionInfo
import org.meshtastic.sdk.NodeId
import org.meshtastic.sdk.RadioClient
import org.meshtastic.sdk.TransportIdentity
import org.meshtastic.sdk.RadioTransportProvider
import org.meshtastic.sdk.getOrNull
import org.meshtastic.sdk.requestPosition

private const val TAG = "LinkManager"

/**
 * Выбор транспорта (BLE / USB) + жизненный цикл [RadioClient] + авто-пинги маяка.
 *
 * ## Два независимых признака узла
 *
 * 1. **online** — «узел сейчас в сети». Берётся из `last_heard` в node-db, которую
 *    пеленгатор отдаёт сразу после handshake. Поэтому список онлайн-нод появляется
 *    мгновенно, без ожидания радио-пакетов — ровно как в приложении Meshtastic
 *    (фильтр «Онлайн», окно [ONLINE_WINDOW_SEC] = 2 часа, как DEFAULT_ONLINE_THRESHOLD SDK).
 * 2. **live** — «узел слышит НАШ приёмник» (rx_rssi есть, hop-ов ноль). Нужно только
 *    для пеленга по уровню сигнала; онлайн-статус от него не зависит.
 *
 * Пинги: requestPosition (POSITION_APP + want_response) раз в PING_PERIOD_S —
 * контролируемая частота замеров без спама в эфир; duty cycle EU_868 — 869.4–869.65 МГц
 * с лимитом 10% (не 1%!), ToA LongFast-пакета ≈0.5–0.65 с.
 *
 * Транспорт передаётся как [TransportIdentity] + [RadioTransportProvider] (фабрика):
 * SDK открывает свежий транспорт на каждую авто-реконнекцию.
 */
class LinkManager(
    /** Контекст радио-I/O (Dispatchers.IO сервиса): транспорт, scan, ping,
     * flood node-db, MeshConvert, колбэки SDK. */
    private val ioScope: CoroutineScope,
    /** Handler nav-engine: СЮДА постятся только короткие результаты для
     * движка (engine.onSample) — никогда блокирующая I/O-работа. */
    private val engineHandler: android.os.Handler,
) {

    /* P0-fix (голодание компаса после потери маяка): колбэки SDK
       (connection/packets/nodes/ownNode) и все циклы (connect, ping, janitor,
       pingAllNodes) живут НА IO. В nav-engine (тот же Handler, что несёт
       сенсорные кадры COMPASS) отдаётся только engine.onSample — короткие
       посты engineHandler.post из onPacket. Раньше reconnect-скан (BleScanner
       до 12 с) + flood node-db (~200 узлов: MeshConvert + rebuildOnline) +
       ping-петля крутились на ОДНОМ Handler'е с компасом: кадры COMPASS
       голодали → gap > RESET_GAP_MS → axisHold.reset() + EMA reset →
       рывок/залипание оси «после переподключения». */

    /** Куда постить готовые MeshSample на nav-engine (engine.onSample).
     * Регистрируется сервисом в onCreate ДО любого connect. */
    @Volatile
    private var onSampleToEngine: ((MeshSample) -> Unit)? = null

    /** Регистрация коллбэка «готовый sample → движок» (сервис: engine.onSample
     * на nav-engine). */
    fun setSampleSink(sink: (MeshSample) -> Unit) {
        onSampleToEngine = sink
    }

    sealed interface Status {
        data object Disconnected : Status
        data class Connecting(val label: String) : Status
        data class Connected(val label: String, val myNodeNum: Long?) : Status
        data class Error(val message: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Disconnected)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _samples = MutableSharedFlow<MeshSample>(extraBufferCapacity = 64)
    val samples: SharedFlow<MeshSample> = _samples.asSharedFlow()

    /** Все узлы из node-db (включая офлайн и собственный узел). */
    private val _allNodes = MutableStateFlow<Map<Long, MeshNode>>(emptyMap())
    val allNodes: StateFlow<Map<Long, MeshNode>> = _allNodes.asStateFlow()

    /**
     * Узлы, которые сейчас в сети (фильтр «Онлайн» как в приложении Meshtastic):
     * `last_heard` из node-db свежее, либо узел слышался нашим радио только что.
     * Собственный узел пеленгатора исключён.
     */
    private val _onlineNodes = MutableStateFlow<List<MeshNode>>(emptyList())
    val onlineNodes: StateFlow<List<MeshNode>> = _onlineNodes.asStateFlow()

    /**
     * Собственный узел пеленгатора (та станция, к которой подключены). В списке
     * маяков не участвует, но в UI нужен: в приложении Meshtastic он тоже
     * считается одной из «online» нод.
     */
    private val _ownNode = MutableStateFlow<MeshNode?>(null)
    val ownNode: StateFlow<MeshNode?> = _ownNode.asStateFlow()

    private var client: RadioClient? = null
    private val jobs = mutableListOf<Job>()
    private var pingJob: Job? = null
    private var ownNodeNum: Long? = null

    /**
     * T2.1: профиль радио (регион → частоты/duty cycle) — читается при переходе
     * в Connected через admin.getConfig(LORA_CONFIG); при Unknown ускорение
     * пинга запрещено (консервативный откат на 12 с).
     */
    private var radioProfile: RadioProfile = RadioProfile.Unknown

    /** T2.1: скользящий бюджет TX (airtime наших передач за час). */
    private val txBudget = TxBudget.Budget()

    /**
     * T2.1: профиль радио пеленгатора для адаптивного темпа пинга.
     * Unknown — конфиг ещё не прочитан (нет линка/таймер admin): 12 с.
     */
    sealed interface RadioProfile {
        data object Unknown : RadioProfile
        data class Known(val region: LoRaRegionInfo, val freqMHz: Double) : RadioProfile
    }

    /**
     * Живые приёмы нашим радио: узел → (время, rx_rssi, rx_snr, hops).
     * Нужны для пеленга и шкалы сигнала; онлайн-статус от них НЕ зависит.
     */
    private class LiveRx(val atMs: Long, val rssi: Int?, val snr: Double?, val hops: Int)

    private val liveRx = mutableMapOf<Long, LiveRx>()

    /** Подключиться транспортом, заданным фабрикой. */
    suspend fun connect(
        identity: TransportIdentity,
        provider: RadioTransportProvider,
        label: String,
    ) {
        disconnectInternal()
        val c = RadioClient.Builder()
            .transport(identity, provider)
            .storage(InMemoryStorageProvider())
            .build()
        client = c
        _status.value = Status.Connecting(label)

        jobs += ioScope.launch { c.connection.collect { onConnectionState(it, label) } }
        jobs += ioScope.launch {
            c.packets.collect { p ->
                // MeshConvert — CPU-работа, остаётся НА IO; в движок уходит
                // готовый MeshSample коротким постом (engineHandler.post).
                runCatching { MeshConvert.toSample(p) }.getOrNull()?.let { s -> onPacket(s) }
            }
        }
        jobs += ioScope.launch { c.nodes.collect { onNodeChange(it) } }
        jobs += ioScope.launch {
            c.ownNode.collect { ni ->
                ownNodeNum = ni?.num?.toUInt()?.toLong()
                _ownNode.value = ownNodeNum?.let { _allNodes.value[it] }
                val cur = _status.value
                if (cur is Status.Connected && ni != null) {
                    val numLong = ni.num.toUInt().toLong()
                    if (cur.myNodeNum != numLong) {
                        _status.value = cur.copy(myNodeNum = numLong)
                    }
                }
                rebuildOnline()
            }
        }
        startOnlineJanitor()
        runCatching { c.connect() }.onFailure { e ->
            if (_status.value !is Status.Connected) {
                _status.value = Status.Error(e.message ?: e::class.simpleName.orEmpty())
            }
        }
    }

    suspend fun disconnect() {
        disconnectInternal()
        _status.value = Status.Disconnected
        _allNodes.value = emptyMap()
        _onlineNodes.value = emptyList()
    }

    private suspend fun disconnectInternal() {
        stopPings()
        jobs.forEach { it.cancel() }
        jobs.clear()
        client?.disconnect()
        client = null
        ownNodeNum = null
        liveRx.clear()
    }

    // ── Приём пакетов ───────────────────────────────────────────────────────

    /**
     * Пакет из SDK: обновляем живые замеры и всегда отдаём sample в движок пеленга.
     * Никаких «окон инициализации» — rx_rssi присутствует только у пакета, который
     * реально принял наш радиомодуль в текущей сессии.
     */
    private fun onPacket(s: MeshSample) {
        val nowMs = System.currentTimeMillis()
        if (s.nodeNum != ownNodeNum) {
            // Служебные порты для пеленга бесполезны, но узел от них слышен —
            // запоминаем замер, в фильтр «прямой» не берём.
            val isServicePort = s.portNum == PORT_NODEINFO || s.portNum == PORT_ROUTING
            val direct = !isServicePort && s.hops == 0 && !s.viaMqtt
            liveRx[s.nodeNum] = LiveRx(nowMs, s.rssiDb, s.snr, s.hops)
            if (direct) {
                Log.d(
                    TAG, "📡 Live: node=${s.nodeNum} rssi=${s.rssiDb} snr=${s.snr} " +
                        "hops=${s.hops} port=${s.portNum}",
                )
            }
        }
        // Узел обязан быть в node-db: если Snapshot ещё не пришёл — добавим из пакета.
        if (s.nodeNum != ownNodeNum && s.nodeNum !in _allNodes.value) upsertFromSample(s)
        rebuildOnline()
        _samples.tryEmit(s)
        /* P0-fix: готовый sample — в движок КОРОТКИМ ПОСТОМ на nav-engine.
           Вся работа выше (MeshConvert, rebuildOnline) осталась на IO. */
        engineHandler.post { onSampleToEngine?.invoke(s) }
    }

    /** Узел впервые встречен: заводим запись (имя подтянется из NODEINFO позже). */
    private fun upsertFromSample(s: MeshSample) {
        val nowSec = System.currentTimeMillis() / 1000L
        val node = MeshNode(
            id = s.nodeNum,
            longName = null,
            shortName = null,
            lat = s.position?.lat,
            lon = s.position?.lon,
            lastHeardSec = nowSec,
            lastSnr = s.snr,
            hopsAway = if (s.hops > 0) s.hops else null,
            viaMqtt = s.viaMqtt,
            liveRssiDb = s.rssiDb,
            liveSnr = s.snr,
            liveHops = s.hops,
            liveAgeMs = 0L,
            live = s.hops == 0 && s.rssiDb != null && !s.viaMqtt,
        )
        _allNodes.value = _allNodes.value + (node.id to node)
    }

    /**
     * Активный опрос маяка: POSITION_APP + want_response.
     * Ответ приходит как обычный пакет (с rx_rssi на нашей стороне).
     */
    fun startPingLoop(nodeNum: Long, channelIdx: Int = 0) {
        stopPings()
        pingJob = ioScope.launch {
            while (isActive) {
                val c = client ?: return@launch
                /* T2.1: период пересчитывается на КАЖДОЙ итерации — решение
                   об ускорении живёт в [effectivePingPeriodMs]: профиль радио,
                   бюджет TX и лимит duty cycle. Откат на 12 с автоматический:
                   stopPings/cancel/disconnect обрывают петлю, а новый прогон
                   стартует с консервативного решения при Unknown-профиле. */
                val periodMs = effectivePingPeriodMs()
                val airtimeMs = TxBudget.airtimeMs(
                    TxBudget.PING_RESPONSE_PAYLOAD_BYTES, TxBudget.LONG_FAST,
                )
                runCatching {
                    // Бюджет учитывает КАЖДУЮ нашу передачу (и пинг, и массовый опрос).
                    txBudget.addTx(System.currentTimeMillis(), airtimeMs)
                    c.requestPosition(NodeId(nodeNum.toUInt().toInt()), ChannelIndex(channelIdx))
                }
                delay(periodMs)
            }
        }
    }

    fun stopPings() {
        pingJob?.cancel()
        pingJob = null
    }

    /**
     * T2.1: адаптивный темп пинга (мс). Ускорение до [FAST_PING_PERIOD_S] с
     * разрешено, только если:
     *  - регион EU_868: частоты 869.4–869.65 МГц, duty cycle ≥ 10%;
     *  - часовой бюджет TX: `(airtime/период + прочий TX) ≤ 0.8·лимит`.
     * На каналах с лимитом 1% (и любом другом не-EU_868) — консервативные 12 с;
     * при превышении бюджета — тоже 12 с.
     */
    fun effectivePingPeriodMs(nowMs: Long = System.currentTimeMillis()): Long {
        val profile = radioProfile
        if (profile !is RadioProfile.Known) return PING_PERIOD_S * 1000L
        val r = profile.region
        val airtimeMs = TxBudget.airtimeMs(
            TxBudget.PING_RESPONSE_PAYLOAD_BYTES, TxBudget.LONG_FAST,
        )
        val fast = TxBudget.canSpeedUpPing(
            freqStartMhz = r.freqStartMHz.toDouble(),
            freqEndMhz = r.freqEndMHz.toDouble(),
            dutyCycleLimitPct = r.dutyCyclePercent.toDouble(),
            budget = txBudget,
            airtimeMs = airtimeMs,
            fastPeriodMs = FAST_PING_PERIOD_S * 1000L,
            nowMs = nowMs,
        )
        return if (fast) FAST_PING_PERIOD_S * 1000L else PING_PERIOD_S * 1000L
    }

    /**
     * T2.1: прочитать конфиг радио пеленгатора (регион → частоты/duty cycle из
     * таблицы firmware SDK). Вызывается при переходе в Connected; ошибка/таймер
     * admin — профиль остаётся Unknown → консервативные 12 с.
     */
    private suspend fun refreshRadioProfile() {
        val c = client ?: return
        val cfg = runCatching { c.admin.getConfig(AdminMessage.ConfigType.LORA_CONFIG) }
            .getOrNull()?.getOrNull() ?: return
        val lora: Config.LoRaConfig = cfg.lora ?: return
        val region = LoRaRegionInfo.forRegion(lora.region)
        val freq = if (lora.override_frequency > 0f) lora.override_frequency.toDouble()
        else (region.freqStartMHz + region.freqEndMHz) / 2.0
        radioProfile = RadioProfile.Known(region, freq)
        Log.d(
            TAG,
            "radioProfile: region=${region.region} ${region.freqStartMHz}-${region.freqEndMHz} МГц " +
                "duty=${region.dutyCyclePercent}% overrideFreq=${lora.override_frequency}",
        )
    }

    /**
     * Освежить онлайн-список активным опросом: requestPosition ушёл онлайн-узлам
     * (не всей node-db на 200 узлов — это спам в эфир и час под duty cycle).
     * Пауза ≥5 с: 80 узлов × (ToA LongFast ~0.5 с / 5 с) ≈ 8% duty cycle —
     * предел для EU_868 (10%), при 700 мс эфир коллапсировал бы.
     */
    fun pingAllNodes() {
        val c = client ?: return
        val targets = onlineNodes.value.filter { it.id != ownNodeNum }
        Log.d(TAG, "📡 pingOnline: ${targets.size} online nodes")
        if (targets.isEmpty()) return
        ioScope.launch {
            targets.forEach { node ->
                runCatching {
                    c.requestPosition(NodeId(node.id.toUInt().toInt()), ChannelIndex(0))
                }
                delay(PING_ALL_GAP_MS) // пауза между запросами (duty cycle)
            }
            Log.d(TAG, "📡 pingOnline: done")
        }
    }

    // ── Онлайн ──────────────────────────────────────────────────────────────

    /** Раз в [JANITOR_PERIOD_MS] пересобираем список: записи «протухают» сами. */
    private fun startOnlineJanitor() {
        jobs += ioScope.launch {
            while (isActive) {
                delay(JANITOR_PERIOD_MS)
                if (isActive) rebuildOnline()
            }
        }
    }

    /**
     * «Онлайн» — тот же критерий, что у фильтра Online в приложении Meshtastic:
     * `last_heard` из node-db свежее [ONLINE_WINDOW_SEC] назад. Дополнительно узел
     * считается онлайн, если его слышало наше радио в последние [LIVE_WINDOW_MS]
     * (закрывает расхождение часов пеленгатора и телефона).
     */
    private fun rebuildOnline() {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val own = ownNodeNum
        val online = _allNodes.value.values
            .filter { it.id != own }                                  // пеленгатор сам себе не маяк
            .filter { node ->
                val ageSec = node.networkAgeSec(nowSec)
                val heardByNetwork = ageSec != null &&
                    ageSec <= ONLINE_WINDOW_SEC + CLOCK_SKEW_TOLERANCE_SEC
                val heardByUs = liveRx[node.id]?.let { nowMs - it.atMs <= LIVE_WINDOW_MS } == true
                heardByNetwork || heardByUs
            }
            .map { decorate(it, nowMs) }
            // Сначала те, кого слышит наше радио (годны для пеленга), затем по свежести
            .sortedWith(
                compareByDescending<MeshNode> { it.live }
                    .thenByDescending { it.lastHeardSec },
            )
        if (online.size != _onlineNodes.value.size) {
            Log.d(TAG, "🔄 rebuildOnline: ${online.size} online out of ${_allNodes.value.size} nodes")
            val ownName = ownNodeNum?.let { id -> _allNodes.value[id]?.displayName }
            Log.d(TAG, "   🏠 свой узел пеленгатора: ${ownName ?: ownNodeNum} (в список маяков не входит)")
            online.forEach {
                Log.d(
                    TAG,
                    "   ✅ ${it.displayName} ${it.hexId} " +
                        "last_heard=${it.networkAgeSec(nowSec)}с назад " +
                        "rssi=${it.liveRssiDb} hops_away=${it.hopsAway} " +
                        "live=${it.live} pos=${it.lat != null}",
                )
            }
        }
        _ownNode.value = own?.let { id -> _allNodes.value[id] }
        _onlineNodes.value = online
    }

    /** Приклеиваем к узлу данные живого приёма (RSSI/SNR/hops/давность). */
    private fun decorate(node: MeshNode, nowMs: Long): MeshNode {
        val rx = liveRx[node.id] ?: return node
        val ageMs = nowMs - rx.atMs
        if (ageMs > LIVE_WINDOW_MS) return node
        return node.copy(
            liveRssiDb = rx.rssi ?: node.liveRssiDb,
            liveSnr = rx.snr ?: node.liveSnr,
            liveHops = rx.hops,
            liveAgeMs = ageMs,
            // Пеленгуем только прямой приём: свой rx_rssi + ноль ретрансляций + не MQTT
            live = rx.hops == 0 && rx.rssi != null && !node.viaMqtt,
        )
    }

    private fun onConnectionState(st: ConnectionState, label: String) {
        when (st) {
            is ConnectionState.Connected -> {
                _status.value = Status.Connected(label, client?.ownNode?.value?.num?.toUInt()?.toLong())
                /* T2.1: профиль радио читаем на каждом подключении; пинг-петля
                   (если идёт) на следующей итерации подхватит новый период. */
                ioScope.launch { refreshRadioProfile() }
            }
            is ConnectionState.Connecting -> _status.value = Status.Connecting(label)
            is ConnectionState.Configuring -> _status.value = Status.Connecting("$label (handshake)…")
            is ConnectionState.Reconnecting -> {
                liveRx.clear()
                _status.value = Status.Connecting("$label — реконнект #${st.attempt}")
            }
            is ConnectionState.Failed ->
                _status.value = Status.Error(st.cause.message ?: "связь потеряна")
            else -> Unit
        }
    }

    private fun onNodeChange(ch: org.meshtastic.sdk.NodeChange) {
        when (ch) {
            is org.meshtastic.sdk.NodeChange.Snapshot -> {
                /* P0-fix (flood node-db): конвертация ~200 узлов — CPU-работа
                   НА IO (этот коллбэк уже io-поток). Замер busy: при flood
                   видно, сколько мс поток был занят и совпал ли это с
                   compass-gap в логе компаса. */
                val t0 = android.os.SystemClock.uptimeMillis()
                val map = ch.nodes.values.mapNotNull { n ->
                    runCatching { MeshConvert.toNode(n) }.getOrNull()
                }.associateBy { it.id }
                val busyMs = android.os.SystemClock.uptimeMillis() - t0
                if (busyMs > NODE_DB_BUSY_LOG_MS) {
                    Log.w(TAG, "engine-busy: node-db snapshot ${map.size} узлов = $busyMs мс")
                }
                _allNodes.value = map
                Log.d(TAG, "📋 Snapshot: ${map.size} nodes from device node-db")
                // ONLINE доступен сразу — ждать радио-пакеты не нужно
                rebuildOnline()
            }
            is org.meshtastic.sdk.NodeChange.Added -> {
                Log.d(TAG, "➕ Node added: ${ch.node.num}")
                upsert(ch.node)
            }
            is org.meshtastic.sdk.NodeChange.Updated -> upsert(ch.node)
            is org.meshtastic.sdk.NodeChange.WentOffline,
            is org.meshtastic.sdk.NodeChange.CameOnline,
            -> rebuildOnline()
            is org.meshtastic.sdk.NodeChange.Removed -> {
                Log.d(TAG, "🗑️  Node removed: ${ch.nodeId.raw}")
                val id = ch.nodeId.raw.toUInt().toLong()
                liveRx.remove(id)
                _allNodes.value = _allNodes.value - id
                rebuildOnline()
            }
        }
    }

    private fun upsert(node: org.meshtastic.proto.NodeInfo) {
        val fresh = runCatching { MeshConvert.toNode(node) }.getOrNull() ?: return
        // Данные живого приёма (наш rx_rssi) из node-db не затираем
        val old = _allNodes.value[fresh.id]
        val merged = if (old != null && old.liveRssiDb != null) {
            fresh.copy(liveRssiDb = old.liveRssiDb, liveSnr = old.liveSnr, liveAgeMs = old.liveAgeMs)
        } else {
            fresh
        }
        _allNodes.value = _allNodes.value + (merged.id to merged)
        rebuildOnline()
    }

    companion object {
        /** Темп активных пингов: 1 запрос / 12 с (duty cycle + congestion control). */
        const val PING_PERIOD_S = 12L

        /**
         * T2.1: ускоренный темп пинга — 8 с. Применяется ТОЛЬКО при EU_868
         * (869.4–869.65 МГц, duty ≥ 10%) и непройденном часовым бюджетом;
         * на каналах с лимитом 1% и на всех выходах (stop/disconnect/abort)
         * действует консервативный [PING_PERIOD_S] = 12 с.
         */
        const val FAST_PING_PERIOD_S = 8L

        /**
         * Пауза между запросами при массовом опросе онлайн-узлов: ≥5 с.
         * ToA LongFast-пакета ≈0.5–0.65 с; при паузе 5 с duty cycle ≈10% —
         * предел для EU_868 (869.4–869.65 МГц, лимит 10%, НЕ 1%).
         */
        private const val PING_ALL_GAP_MS = 5000L

        /** NODEINFO_APP из portnums.proto — справочная запись, для пеленга бесполезна. */
        const val PORT_NODEINFO = 4

        /** ROUTING_APP (ACK/NAK) из portnums.proto — служебный трафик. */
        const val PORT_ROUTING = 5

        /**
         * «Онлайн» = last_heard свежее этого окна. Совпадает с фильтрами
         * Meshtastic Android (DEFAULT_ONLINE_THRESHOLD = 2 часа).
         */
        const val ONLINE_WINDOW_SEC = 2 * 3600L

        /** «Слышит наше радио» — окно свежести живого приёма. */
        private const val LIVE_WINDOW_MS = 5 * 60_000L

        /**
         * Допуск на расхождение часов пеленгатора и телефона: last_heard ставит
         * пеленгатор своим временем, а окно считаем по часам телефона.
         */
        private const val CLOCK_SKEW_TOLERANCE_SEC = 15 * 60L

        /** Период пересборки онлайн-списка (окно в 2 часа — чаще не нужно). */
        private const val JANITOR_PERIOD_MS = 60_000L

        /** P0-fix: flood node-db дольше — логируем busy (диагностика голодания
         * компаса в полевым логе; на nav-engine больше не влияет). */
        private const val NODE_DB_BUSY_LOG_MS = 100L
    }
}