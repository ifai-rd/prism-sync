package app.prismsync.core

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.util.UUID

@Serializable
data class HistoryEvent(
    val id: String = UUID.randomUUID().toString(),
    val date: Long = System.currentTimeMillis(),
    val kind: String,          // sent | received | backup | paired | failed
    val title: String,
    val detail: String,
)

/** What is coming in right now, for the receive card and the notification. */
data class IncomingState(
    val from: String? = null,
    val files: Int = 0,
    val bytes: Long = 0,
    val lastName: String? = null,
    val lastActivity: Long = 0,
) {
    val active get() = from != null && System.currentTimeMillis() - lastActivity < 8000
}

/** Process-wide services. Created once in [app.prismsync.PrismApp]. */
class AppState(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val identity = DeviceIdentity(context)
    val peers = PeerStore(context)
    val discovery = Discovery(context, identity)

    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<HistoryEvent>> = _history
    private val _received = MutableStateFlow<List<ReceivedEntry>>(emptyList())
    val received: StateFlow<List<ReceivedEntry>> = _received
    private val _incoming = MutableStateFlow(IncomingState())
    val incoming: StateFlow<IncomingState> = _incoming
    private val _pairingCode = MutableStateFlow<PairingCode?>(null)
    val pairingCode: StateFlow<PairingCode?> = _pairingCode
    private val _paired = MutableSharedFlow<Peer>(extraBufferCapacity = 4)
    val paired: SharedFlow<Peer> = _paired
    private val _serverPort = MutableStateFlow(0)
    val serverPort: StateFlow<Int> = _serverPort

    val receiver = Receiver(context, identity, peers, ::onReceiveEvent)
    val sender = Sender(context, identity, peers, discovery, scope) { s -> recordRun(s) }
    val folders = app.prismsync.sync.FolderSync(context, identity, peers, discovery, scope, ::log)
    private val server = HttpServer { receiver.handle(it) }

    init {
        receiver.folderHandler = folders::handle
    }
    private var multicastLock: WifiManager.MulticastLock? = null
    private var running = false

    @Synchronized
    fun start() {
        if (running) return
        running = true
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("prism-sync").apply { setReferenceCounted(false); acquire() }
        val port = server.start(Prism.DEFAULT_PORT)
        _serverPort.value = port
        discovery.advertise(port)
        discovery.startBrowsing()
        folders.start()
        scope.launch {
            receiver.pruneIndex()
            _received.value = receiver.recentEntries()
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        discovery.unadvertise()
        discovery.stopBrowsing()
        folders.stop()
        server.stop()
        multicastLock?.release()
    }

    fun rename(name: String) {
        identity.name = name
        if (running) discovery.advertise(_serverPort.value)
    }

    // Pairing

    fun refreshPairingCode() {
        val (secret, expires) = receiver.newPairingSecret()
        _pairingCode.value = PairingCode(identity.id, identity.name, Platform.ANDROID, Discovery.localIpv4(),
            _serverPort.value.takeIf { it > 0 } ?: Prism.DEFAULT_PORT, secret, expires)
        scope.launch {
            val current = _pairingCode.value
            delay(280_000)
            if (_pairingCode.value === current) refreshPairingCode()
        }
    }

    fun hidePairingCode() { _pairingCode.value = null }

    suspend fun pair(scanned: String): Peer {
        val code = PairingCode.parse(scanned)
        val peer = PeerClient.pair(code, identity, _serverPort.value)
        peers.upsert(peer)
        log("paired", "已与 ${peer.name} 配对", peer.platform.label)
        _paired.tryEmit(peer)
        return peer
    }

    fun unpair(peer: Peer) {
        peers.remove(peer.id)
        ConfirmedStore.reset(context, peer.id)
    }

    fun send(uris: List<Uri>, peer: Peer) = sender.send(uris, peer)

    // Events

    private fun onReceiveEvent(event: ReceiveEvent) {
        when (event) {
            is ReceiveEvent.Paired -> {
                log("paired", "已与 ${event.peer.name} 配对", event.peer.platform.label)
                _paired.tryEmit(event.peer)
                if (_pairingCode.value != null) refreshPairingCode()
            }
            is ReceiveEvent.ChunkReceived -> _incoming.update {
                val same = it.from == event.from && System.currentTimeMillis() - it.lastActivity < 60_000
                IncomingState(event.from, if (same) it.files else 0, (if (same) it.bytes else 0) + event.bytes,
                    event.name ?: it.lastName, System.currentTimeMillis())
            }
            is ReceiveEvent.FileStored -> {
                _incoming.update { it.copy(from = event.from, files = it.files + 1, lastName = event.name, lastActivity = System.currentTimeMillis()) }
                _received.value = receiver.recentEntries()
            }
            is ReceiveEvent.SessionEnded -> {
                if (event.sent + event.failed > 0) {
                    log(if (event.failed > 0) "failed" else "received", "收到 ${event.sent} 个文件",
                        "来自 ${event.from}" + (if (event.skipped > 0) " · 跳过 ${event.skipped} 个重复" else "") +
                            (if (event.failed > 0) " · ${event.failed} 个失败" else ""))
                }
                _incoming.value = IncomingState()
            }
        }
    }

    private fun recordRun(s: TransferState) {
        when (s.phase) {
            TransferState.Phase.FINISHED -> log("sent", "已发送 ${s.sent} 个文件",
                "到 ${s.peerName} · 跳过 ${s.skipped} 个重复" + if (s.failed > 0) " · ${s.failed} 个失败" else "")
            TransferState.Phase.FAILED -> log("failed", "${s.title}中断", s.message.orEmpty())
            else -> Unit
        }
    }

    private val historyFile = File(context.filesDir, "history.json")
    private val historySerializer = ListSerializer(HistoryEvent.serializer())

    fun log(kind: String, title: String, detail: String) {
        _history.update { (listOf(HistoryEvent(kind = kind, title = title, detail = detail)) + it).take(300) }
        scope.launch(Dispatchers.IO) { historyFile.writeText(Prism.json.encodeToString(historySerializer, _history.value)) }
    }

    private fun loadHistory(): List<HistoryEvent> = runCatching {
        Prism.json.decodeFromString(historySerializer, File(context.filesDir, "history.json").readText())
    }.getOrDefault(emptyList())
}
