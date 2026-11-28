package app.prismsync.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

data class TransferState(
    val phase: Phase = Phase.IDLE,
    val title: String = "",
    val peerName: String = "",
    val total: Int = 0,
    val done: Int = 0,
    val sent: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val bytesSent: Long = 0,
    val bytesPerSecond: Double = 0.0,
    val currentName: String = "",
    val errors: List<String> = emptyList(),
    val message: String? = null,
) {
    enum class Phase { IDLE, CONNECTING, PREPARING, TRANSFERRING, FINISHED, FAILED }
    val active get() = phase == Phase.CONNECTING || phase == Phase.PREPARING || phase == Phase.TRANSFERRING
    val fraction get() = if (total == 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
}

/** Sends picked content URIs (photos, videos, documents) to a peer. */
class Sender(
    private val context: Context,
    private val identity: DeviceIdentity,
    private val peers: PeerStore,
    private val discovery: Discovery,
    private val scope: CoroutineScope,
    private val onFinish: (TransferState) -> Unit,
) {
    private val _state = MutableStateFlow(TransferState())
    val state: StateFlow<TransferState> = _state
    private var job: Job? = null
    private val window = ArrayDeque<Pair<Long, Long>>()

    fun cancel() { job?.cancel() }

    fun send(uris: List<Uri>, peer: Peer, title: String = "发送文件") {
        if (_state.value.active) return
        _state.value = TransferState(phase = TransferState.Phase.CONNECTING, title = title, peerName = peer.name, total = uris.size)
        window.clear()
        job = scope.launch(Dispatchers.IO) {
            try {
                run(uris, peer)
                _state.update { it.copy(phase = TransferState.Phase.FINISHED, currentName = "") }
            } catch (e: CancellationException) {
                _state.update { it.copy(phase = TransferState.Phase.FAILED, message = "已取消") }
            } catch (e: Exception) {
                _state.update { it.copy(phase = TransferState.Phase.FAILED, message = e.message ?: e.toString()) }
            }
            onFinish(_state.value)
        }
    }

    private suspend fun run(uris: List<Uri>, peer: Peer) {
        val (host, port) = discovery.resolve(peer) ?: throw PrismException.PeerUnreachable
        peers.updateAddress(peer.id, host, port)
        val client = PeerClient(peer, identity, host, port)
        val confirmed = ConfirmedStore(context, peer.id)
        val session = UUID.randomUUID().toString()
        val resolver = context.contentResolver
        _state.update { it.copy(phase = TransferState.Phase.TRANSFERRING) }

        try {
            for (batch in uris.chunked(100)) {
                val metas = mutableListOf<Pair<FileMeta, Uri>>()
                for (uri in batch) {
                    try {
                        val meta = describe(uri)
                        if (meta.sha256 in confirmed.hashes) _state.update { it.copy(skipped = it.skipped + 1, done = it.done + 1) }
                        else metas += meta to uri
                    } catch (e: Exception) {
                        fail(uri.lastPathSegment ?: "文件", e)
                    }
                }
                if (metas.isEmpty()) continue
                val states = client.manifest(session, metas.map { it.first }).associateBy { it.sha256 }
                for ((meta, uri) in metas) {
                    val st = states[meta.sha256]
                    if (st == null || st.state != "need") {
                        confirmed.add(meta.sha256)
                        _state.update { it.copy(skipped = it.skipped + 1, done = it.done + 1) }
                        continue
                    }
                    _state.update { it.copy(currentName = meta.name) }
                    try {
                        client.upload(meta, st.offset ?: 0, { resolver.openInputStream(uri)!! }) { delta -> account(delta) }
                        confirmed.add(meta.sha256)
                        _state.update { it.copy(sent = it.sent + 1, done = it.done + 1) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: PrismException) {
                        if (e.isFatal) throw e
                        fail(meta.name, e)
                    } catch (e: Exception) {
                        fail(meta.name, e)
                    }
                }
            }
            val s = _state.value
            client.endSession(SessionEndRequest(session, s.sent, s.skipped, s.failed))
        } finally {
            withContext(Dispatchers.IO) { confirmed.save() }
        }
    }

    private fun fail(name: String, e: Exception) {
        _state.update { it.copy(failed = it.failed + 1, done = it.done + 1, errors = it.errors + "$name：${e.message}") }
    }

    private fun account(delta: Long) {
        val now = System.currentTimeMillis()
        val total = _state.value.bytesSent + delta
        window.addLast(now to total)
        while (window.isNotEmpty() && now - window.first().first > 5000) window.removeFirst()
        val first = window.first()
        val speed = if (now - first.first > 500) (total - first.second) * 1000.0 / (now - first.first) else _state.value.bytesPerSecond
        _state.update { it.copy(bytesSent = total, bytesPerSecond = speed) }
    }

    private fun describe(uri: Uri): FileMeta {
        val resolver = context.contentResolver
        var name = uri.lastPathSegment ?: "file"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { name = it }
        }
        val mime = resolver.getType(uri).orEmpty()
        val kind = when {
            mime.startsWith("image/") -> "image"
            mime.startsWith("video/") -> "video"
            else -> "file"
        }
        val (hash, size) = Hashing.sha256Hex(resolver.openInputStream(uri) ?: error("无法读取 $name"))
        val modified = runCatching {
            resolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns.DATE_MODIFIED), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) * 1000 else null
            }
        }.getOrNull()
        val taken = runCatching {
            resolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns.DATE_TAKEN), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
        }.getOrNull()
        return FileMeta(hash, size, name, kind, created = taken ?: modified, modified = modified)
    }
}
