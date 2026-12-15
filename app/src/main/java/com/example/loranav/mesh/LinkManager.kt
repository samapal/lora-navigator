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
import org.meshtastic.sdk.ChannelIndex
import org.meshtastic.sdk.ConnectionState
import org.meshtastic.sdk.InMemoryStorageProvider
import org.meshtastic.sdk.NodeId
import org.meshtastic.sdk.RadioClient
import org.meshtastic.sdk.TransportIdentity
import org.meshtastic.sdk.RadioTransportProvider
import org.meshtastic.sdk.requestPosition

private const val TAG = "LinkManager"

/**
 * Выбор транспорта (BLE / USB) + жизненный цикл [RadioClient] + авто-пинги маяка.
 *
 * Пинги: requestPosition (POSITION_APP + want_response) раз в PING_PERIOD_S —
 * контролируемая частота замеров без спама в эфир; duty cycle EU 868 (1%)
 * не нарушается (LONG_FAST airtime ≈ 0.45 с).
 *
 * Транспорт передаётся как [TransportIdentity] + [RadioTransportProvider] (фабрика):
 * SDK открывает свежий транспорт на каждую авто-реконнекцию.
 */
class LinkManager(private val scope: CoroutineScope) {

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
     * Узлы, реально СЛЫШАННЫЕ пеленгатором по радио за ONLINE_WINDOW_SEC —
     * только они годятся в список «модули в эфире». Собственный узел пеленгатора
     * исключён.
     */
    private val _onlineNodes = MutableStateFlow<List<MeshNode>>(emptyList())
    val onlineNodes: StateFlow<List<MeshNode>> = _onlineNodes.asStateFlow()

    private var client: RadioClient? = null
    private val jobs = mutableListOf<Job>()
    private var pingJob: Job? = null
    private var ownNodeNum: Long? = null
    /** Время перехода в Connected (мс) — для отсечения replay-пакетов при реконнекте. */
    private var connectedAtMs: Long = 0L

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

        jobs += scope.launch { c.connection.collect { onConnectionState(it, label) } }
        jobs += scope.launch {
            c.packets.collect { p ->
                runCatching { MeshConvert.toSample(p) }.getOrNull()?.let { s ->
                    val isConnected = _status.value is Status.Connected
                    val isAfterInitDelay = isConnected &&
                        (System.currentTimeMillis() - connectedAtMs) > INIT_DELAY_MS

                    Log.d(TAG, "📦 Packet: node=${s.nodeNum} hops=${s.hops} rssi=${s.rssiDb} port=${s.portNum} " +
                        "afterDelay=$isAfterInitDelay")

                    if (!isAfterInitDelay) {
                        Log.d(TAG, "⏭️  Skipping packet (init delay): node=${s.nodeNum}")
                        return@let
                    }

                    // «Узел рядом» = пакет реально принят радио прямо сейчас:
                    //  - rssiDb != null (пакет принят нашим радио; null = replay/служебный)
                    //  - hops == 0 (прямой, не через ретранслятор)
                    //  - НЕ NodeInfo (port 5) и не RoutingApp (port 65) — служебные
                    //  - НЕ свой узел (пеленгатор сам себе не маяк)
                    val isServicePort = s.portNum == PORT_NODEINFO || s.portNum == 65
                    val isOwnNode = s.nodeNum == ownNodeNum
                    if (s.hops == 0 && s.rssiDb != null && !isServicePort && !isOwnNode) {
                        Log.d(TAG, "✅ Marking online: node=${s.nodeNum}")
                        touchOnline(s.nodeNum)
                    }
                    _samples.tryEmit(s)
                }
            }
        }
        jobs += scope.launch { c.nodes.collect { onNodeChange(it) } }
        jobs += scope.launch {
            c.ownNode.collect { ni ->
                ownNodeNum = ni?.num?.toUInt()?.toLong()
                Log.d(TAG, "🏠 ownNodeNum set to: $ownNodeNum")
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
        // Автоматически опросить все узлы после задержки инициализации
        jobs += scope.launch {
            delay(INIT_DELAY_MS + 2000) // ждём задержку + 2 секунды запаса
            Log.d(TAG, "📡 Auto-pinging all nodes after init delay")
            pingAllNodes()
        }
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
        lastHeardMs.clear()
    }

    private suspend fun disconnectInternal() {
        stopPings()
        jobs.forEach { it.cancel() }
        jobs.clear()
        client?.disconnect()
        client = null
        ownNodeNum = null
    }

    /**
     * Активный опрос маяка: POSITION_APP + want_response.
     * Ответ приходит как обычный пакет (с rx_rssi на нашей стороне).
     */
    fun startPingLoop(nodeNum: Long, channelIdx: Int = 0, periodSec: Long = PING_PERIOD_S) {
        stopPings()
        pingJob = scope.launch {
            while (isActive) {
                val c = client ?: return@launch
                runCatching { c.requestPosition(NodeId(nodeNum.toUInt().toInt()), ChannelIndex(channelIdx)) }
                delay(periodSec * 1000)
            }
        }
    }

    fun stopPings() {
        pingJob?.cancel()
        pingJob = null
    }

    /**
     * Активно опросить все известные узлы (как на экране Meshtastic).
     * Отправляет requestPosition с want_response каждому узлу — он ответит,
     * и мы его увидим в online-списке.
     */
    fun pingAllNodes() {
        val c = client ?: return
        val nodesToSkip = setOf(ownNodeNum)
        scope.launch {
            _allNodes.value.values
                .filter { it.id !in nodesToSkip }
                .forEach { node ->
                    runCatching {
                        c.requestPosition(NodeId(node.id.toUInt().toInt()), ChannelIndex(0))
                    }
                    delay(500) // пауза между запросами (duty cycle)
                }
        }
    }

    // ── Онлайн-окно ────────────────────────────────────────────────────────

    /**
     * «Онлайн» = радио-пакет узла принят пеленгатором менее ONLINE_WINDOW_MS назад.
     * last_heard из node-db НЕ используем: это время, когда узел был услышан ЛЮБОЙ
     * станцией сети (в т.ч. через ретрансляцию за километры).
     */
    private val lastHeardMs = mutableMapOf<Long, Long>()

    private fun touchOnline(nodeNum: Long) {
        lastHeardMs[nodeNum] = System.currentTimeMillis()
        rebuildOnline()
    }

    /** Раз в пол-окна вычищаем протухшие записи и пересобираем список. */
    private fun startOnlineJanitor() {
        jobs += scope.launch {
            while (isActive) {
                delay(ONLINE_WINDOW_MS / 2)
                val now = System.currentTimeMillis()
                if (lastHeardMs.values.removeAll { now - it >= ONLINE_WINDOW_MS }) rebuildOnline()
            }
        }
    }

    private fun rebuildOnline() {
        val now = System.currentTimeMillis()
        val online = _allNodes.value.values
            .filter { it.id != ownNodeNum }                      // пеленгатор сам себе не маяк
            .filter { node ->
                val lastHeard = lastHeardMs[node.id]
                lastHeard != null && (now - lastHeard) < ONLINE_WINDOW_MS
            }
            .sortedByDescending { lastHeardMs[it.id] ?: 0L }
        Log.d(TAG, "🔄 rebuildOnline: ${online.size} online nodes out of ${_allNodes.value.size} total")
        online.forEach { node ->
            val age = now - (lastHeardMs[node.id] ?: 0L)
            Log.d(TAG, "  ✅ Online: ${node.hexId} (${node.longName}) age=${age}ms")
        }
        _onlineNodes.value = online
    }

    private fun onConnectionState(st: ConnectionState, label: String) {
        when (st) {
            is ConnectionState.Connected -> {
                // Запоминаем время перехода в Connected — для отсечения replay-пакетов
                connectedAtMs = System.currentTimeMillis()
                _status.value = Status.Connected(label, client?.ownNode?.value?.num?.toUInt()?.toLong())
            }
            is ConnectionState.Connecting -> _status.value = Status.Connecting(label)
            is ConnectionState.Configuring -> _status.value = Status.Connecting("$label (handshake)…")
            is ConnectionState.Reconnecting ->
                _status.value = Status.Connecting("$label — реконнект #${st.attempt}")
            is ConnectionState.Failed ->
                _status.value = Status.Error(st.cause.message ?: "связь потеряна")
            else -> Unit
        }
    }

    private fun onNodeChange(ch: org.meshtastic.sdk.NodeChange) {
        when (ch) {
            is org.meshtastic.sdk.NodeChange.Snapshot -> {
                Log.d(TAG, "📋 Snapshot received: ${ch.nodes.size} nodes, clearing lastHeardMs")
                // При получении Snapshot очищаем lastHeardMs — это начало выгрузки node-db,
                // и старые записи не должны влиять на online-статус после реконнекта
                lastHeardMs.clear()
                val map = ch.nodes.values.mapNotNull { n ->
                    runCatching { MeshConvert.toNode(n) }.getOrNull()
                }.associateBy { it.id }
                _allNodes.value = map
                Log.d(TAG, "📋 Loaded ${map.size} nodes from snapshot")
                rebuildOnline()
            }
            is org.meshtastic.sdk.NodeChange.Added -> {
                Log.d(TAG, "➕ Node added: ${ch.node.num}")
                upsert(ch.node)
            }
            is org.meshtastic.sdk.NodeChange.Updated -> {
                Log.d(TAG, "🔄 Node updated: ${ch.node.num}")
                upsert(ch.node)
            }
            is org.meshtastic.sdk.NodeChange.WentOffline -> {
                Log.d(TAG, "🔴 Node went offline: ${ch.nodeId.raw}")
                // Узел вышел из сети — сразу убираем из online-списка
                lastHeardMs.remove(ch.nodeId.raw.toLong())
                rebuildOnline()
            }
            is org.meshtastic.sdk.NodeChange.Removed -> {
                Log.d(TAG, "🗑️  Node removed: ${ch.nodeId.raw}")
                lastHeardMs.remove(ch.nodeId.raw.toLong())
                rebuildOnline()
            }
            else -> Log.d(TAG, "❓ Unknown NodeChange: $ch")
        }
    }

    private fun upsert(node: org.meshtastic.proto.NodeInfo) {
        val n = runCatching { MeshConvert.toNode(node) }.getOrNull() ?: return
        _allNodes.value = _allNodes.value + (n.id to n)
        // ВАЖНО: NodeInfo из node-db НЕ делает узел онлайн — это справочная запись
        // (в т.ч. про узлы за ретрансляторами). Онлайн — только по принятым пакетам.
        rebuildOnline()
    }

    companion object {
        /** Темп активных пингов: 1 запрос / 12 с (duty cycle + congestion control). */
        const val PING_PERIOD_S = 12L

        /** NODEINFO_APP из mesh.proto — справочные записи, не радио-трафик. */
        const val PORT_NODEINFO = 5

        /** «Онлайн» = радио-пакет от узла принят пеленгатором менее этой давности назад. */
        const val ONLINE_WINDOW_SEC = 60L
        private const val ONLINE_WINDOW_MS = ONLINE_WINDOW_SEC * 1000L

        /** Задержка после Connected перед началом отслеживания online (отсечение replay). */
        private const val INIT_DELAY_MS = 15_000L
    }
}