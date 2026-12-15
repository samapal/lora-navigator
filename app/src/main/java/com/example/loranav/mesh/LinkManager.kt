package com.example.loranav.mesh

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
        data class Connected(val label: String, val myNodeNum: Int?) : Status
        data class Error(val message: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Disconnected)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _samples = MutableSharedFlow<MeshSample>(extraBufferCapacity = 64)
    val samples: SharedFlow<MeshSample> = _samples.asSharedFlow()

    /** Все узлы из node-db (включая офлайн и собственный узел). */
    private val _allNodes = MutableStateFlow<Map<Int, MeshNode>>(emptyMap())
    val allNodes: StateFlow<Map<Int, MeshNode>> = _allNodes.asStateFlow()

    /**
     * Узлы, реально слышанные в эфире за ONLINE_WINDOW_SEC — только они годятся
     * в список «модули в эфире» для выбора маяка. Собственный узел пеленгатора исключён.
     */
    private val _onlineNodes = MutableStateFlow<List<MeshNode>>(emptyList())
    val onlineNodes: StateFlow<List<MeshNode>> = _onlineNodes.asStateFlow()

    private var client: RadioClient? = null
    private val jobs = mutableListOf<Job>()
    private var pingJob: Job? = null
    private var ownNodeNum: Int? = null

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
                    // Любая принятая посылка = узел онлайн, обновляем окно
                    touchOnline(s.nodeNum)
                    _samples.tryEmit(s)
                }
            }
        }
        jobs += scope.launch { c.nodes.collect { onNodeChange(it) } }
        jobs += scope.launch {
            c.ownNode.collect { ni ->
                ownNodeNum = ni?.num
                val cur = _status.value
                if (cur is Status.Connected && ni != null && cur.myNodeNum != ni.num) {
                    _status.value = cur.copy(myNodeNum = ni.num)
                }
                rebuildOnline()
            }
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
    fun startPingLoop(nodeNum: Int, channelIdx: Int = 0, periodSec: Long = PING_PERIOD_S) {
        stopPings()
        pingJob = scope.launch {
            while (isActive) {
                val c = client ?: return@launch
                runCatching { c.requestPosition(NodeId(nodeNum), ChannelIndex(channelIdx)) }
                delay(periodSec * 1000)
            }
        }
    }

    fun stopPings() {
        pingJob?.cancel()
        pingJob = null
    }

    // ── Онлайн-окно ────────────────────────────────────────────────────────

    /** Момент последнего приёма пакета от узла (epoch ms); узлы вне окна не показываем. */
    private val lastHeardMs = mutableMapOf<Int, Long>()

    private fun touchOnline(nodeNum: Int) {
        lastHeardMs[nodeNum] = System.currentTimeMillis()
        rebuildOnline()
    }

    private fun rebuildOnline() {
        val now = System.currentTimeMillis()
        val online = _allNodes.value.values
            .filter { it.id != ownNodeNum }                      // пеленгатор сам себе не маяк
            .filter { (now - (lastHeardMs[it.id] ?: Long.MIN_VALUE)) < ONLINE_WINDOW_MS }
            .sortedByDescending { lastHeardMs[it.id] ?: 0L }
        _onlineNodes.value = online
    }

    private fun onConnectionState(st: ConnectionState, label: String) {
        when (st) {
            is ConnectionState.Connected ->
                _status.value = Status.Connected(label, client?.ownNode?.value?.num)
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
                val map = ch.nodes.values.mapNotNull { n ->
                    runCatching { MeshConvert.toNode(n) }.getOrNull()
                }.associateBy { it.id }
                _allNodes.value = map
                rebuildOnline()
            }
            is org.meshtastic.sdk.NodeChange.Added -> upsert(ch.node)
            is org.meshtastic.sdk.NodeChange.Updated -> upsert(ch.node)
            else -> Unit
        }
    }

    private fun upsert(node: org.meshtastic.proto.NodeInfo) {
        val n = runCatching { MeshConvert.toNode(node) }.getOrNull() ?: return
        _allNodes.value = _allNodes.value + (n.id to n)
        // NodeInfo-пакет сам по себе — признак, что узел в сети
        if (n.id != ownNodeNum) lastHeardMs[n.id] = System.currentTimeMillis()
        rebuildOnline()
    }

    companion object {
        /** Темп активных пингов: 1 запрос / 12 с (duty cycle + congestion control). */
        const val PING_PERIOD_S = 12L

        /** «Онлайн» = пакет или NodeInfo от узла менее этой давности. */
        const val ONLINE_WINDOW_SEC = 120L
        private const val ONLINE_WINDOW_MS = ONLINE_WINDOW_SEC * 1000L
    }
}