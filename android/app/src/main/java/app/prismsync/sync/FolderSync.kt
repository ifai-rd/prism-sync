package app.prismsync.sync

import android.content.Context
import android.net.Uri
import app.prismsync.core.CommitResponse
import app.prismsync.core.DeviceIdentity
import app.prismsync.core.Discovery
import app.prismsync.core.ErrorBody
import app.prismsync.core.Peer
import app.prismsync.core.PeerClient
import app.prismsync.core.PeerStore
import app.prismsync.core.Prism
import app.prismsync.core.PrismException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/**
 * Two-way folder sync (PROTOCOL.md §9): scans local folders, serves our index and content
 * to members, and pulls theirs. One [Mutex] per folder serialises scans and pulls; the
 * index itself is also guarded by its own monitor because the HTTP server reads it.
 */
class FolderSync(
    private val context: Context,
    private val identity: DeviceIdentity,
    private val peers: PeerStore,
    private val discovery: Discovery,
    private val scope: CoroutineScope,
    private val log: (kind: String, title: String, detail: String) -> Unit,
) {
    private val dir = File(context.filesDir, "folders").apply { mkdirs() }
    private val foldersFile = File(dir, "folders.json")
    private val invitesFile = File(dir, "invites.json")
    private val folderSer = ListSerializer(SyncFolder.serializer())
    private val inviteSer = ListSerializer(FolderInvite.serializer())

    private val _folders = MutableStateFlow(read(foldersFile, folderSer))
    val folders: StateFlow<List<SyncFolder>> = _folders
    private val _invites = MutableStateFlow(read(invitesFile, inviteSer))
    val invites: StateFlow<List<FolderInvite>> = _invites
    private val _status = MutableStateFlow<Map<String, FolderStatus>>(emptyMap())
    val status: StateFlow<Map<String, FolderStatus>> = _status

    private val indexes = HashMap<String, FolderIndex>()
    private val remoteSeq = HashMap<String, MutableMap<String, Long>>()
    private val trees = HashMap<String, SafTree>()
    private val locks = HashMap<String, Mutex>()
    private val wake = Channel<String?>(Channel.CONFLATED)
    private var loop: Job? = null

    // Lifecycle

    fun start() {
        if (loop != null) return
        loop = scope.launch(Dispatchers.IO) {
            while (true) {
                val only = withTimeoutOrNull(60_000) { wake.receive() }
                for (f in _folders.value) if (!f.paused && (only == null || only == f.id)) {
                    runCatching { syncFolder(f) }
                }
            }
        }
        wake.trySend(null)
    }

    fun stop() { loop?.cancel(); loop = null }

    fun syncNow(folderId: String? = null) { wake.trySend(folderId) }

    // User actions

    fun create(label: String, uri: Uri, mode: FolderMode = FolderMode.sendreceive): SyncFolder {
        val f = SyncFolder(UUID.randomUUID().toString(), label, uri.toString(), mode)
        saveFolders(_folders.value + f)
        syncNow(f.id)
        return f
    }

    /** Offers [folder] to [peer]. The peer joins once its user accepts. */
    suspend fun share(folder: SyncFolder, peer: Peer, suggested: FolderMode = FolderMode.sendreceive) {
        val client = client(peer) ?: throw PrismException.PeerUnreachable
        val r = client.call("POST", "/v1/folders/offer", "", FolderOfferRequest(folder.id, folder.label, suggested),
            FolderOfferRequest.serializer(), CommitResponse.serializer())
        if (r.value == null) throw PrismException.BadResponse(r.status, r.error?.error)
        update(folder.id) { it.copy(peers = (it.peers + peer.id).distinct()) }
        log("folder", "已邀请 ${peer.name} 同步「${folder.label}」", "对方接受后开始同步")
    }

    suspend fun accept(invite: FolderInvite, uri: Uri, mode: FolderMode) {
        val existing = _folders.value.firstOrNull { it.id == invite.folderId }
        if (existing == null) {
            saveFolders(_folders.value + SyncFolder(invite.folderId, invite.label, uri.toString(), mode, listOf(invite.peerId)))
        } else {
            update(invite.folderId) { it.copy(peers = (it.peers + invite.peerId).distinct()) }
        }
        dismiss(invite)
        peers.peer(invite.peerId)?.let { peer ->
            runCatching {
                client(peer)?.call("POST", "/v1/folders/${invite.folderId}/accept", "", FolderAcceptRequest(mode),
                    FolderAcceptRequest.serializer(), CommitResponse.serializer())
            }
        }
        log("folder", "开始同步「${invite.label}」", "与 ${invite.peerName}")
        syncNow(invite.folderId)
    }

    fun dismiss(invite: FolderInvite) = saveInvites(_invites.value.filterNot { it.folderId == invite.folderId && it.peerId == invite.peerId })

    fun setPaused(folderId: String, paused: Boolean) = update(folderId) { it.copy(paused = paused) }
    fun setMode(folderId: String, mode: FolderMode) = update(folderId) { it.copy(mode = mode) }

    /** Stops syncing; files stay where they are. */
    suspend fun remove(folder: SyncFolder) {
        saveFolders(_folders.value.filterNot { it.id == folder.id })
        synchronized(indexes) { indexes.remove(folder.id); trees.remove(folder.id); remoteSeq.remove(folder.id) }
        File(dir, "${folder.id}.json").delete()
        runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(folder.uri),
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        for (id in folder.peers) peers.peer(id)?.let { p ->
            runCatching { client(p)?.exchange("POST", "/v1/folders/${folder.id}/leave", "", "{}".toByteArray()) }
        }
        _status.update { it - folder.id }
    }

    // Server side (§9.1, 9.3, 9.5)

    suspend fun handle(method: String, parts: List<String>, body: ByteArray, peer: Peer): Pair<Int, ByteArray>? {
        if (method != "POST") return null
        if (parts == listOf("v1", "folders", "offer")) {
            val o = decode(FolderOfferRequest.serializer(), body) ?: return err(400, "bad_request")
            val joined = _folders.value.firstOrNull { it.id == o.folderId }
            if (joined != null) {
                update(o.folderId) { it.copy(peers = (it.peers + peer.id).distinct()) }
                syncNow(o.folderId)
            } else {
                saveInvites(_invites.value.filterNot { it.folderId == o.folderId && it.peerId == peer.id } +
                    FolderInvite(o.folderId, o.label, o.mode, peer.id, peer.name))
                log("folder", "${peer.name} 邀请你同步「${o.label}」", "在「文件夹」里选择保存位置即可开始")
            }
            return ok(CommitResponse("ok"), CommitResponse.serializer())
        }
        if (parts.size != 4) return null
        val folderId = parts[2]
        val folder = _folders.value.firstOrNull { it.id == folderId }
        if (folder == null || peer.id !in folder.peers) return err(404, "unknown_folder")
        return when (parts[3]) {
            "accept" -> { syncNow(folderId); ok(CommitResponse("ok"), CommitResponse.serializer()) }
            "leave" -> {
                update(folderId) { it.copy(peers = it.peers - peer.id) }
                ok(CommitResponse("ok"), CommitResponse.serializer())
            }
            "poke" -> { syncNow(folderId); ok(CommitResponse("ok"), CommitResponse.serializer()) }
            "index" -> {
                val req = decode(IndexRequest.serializer(), body) ?: return err(400, "bad_request")
                val idx = index(folder)
                val (entries, seq) = synchronized(idx) {
                    // A sendonly peer's changes are not wanted by us, but the index is still served
                    // whole: the requester applies its own mode. receiveonly folders publish nothing local.
                    idx.since(req.since, INDEX_PAGE) to idx.seq
                }
                val more = entries.size == INDEX_PAGE
                ok(IndexResponse(if (more) entries.last().seq else seq, entries, more), IndexResponse.serializer())
            }
            "fetch" -> {
                val req = decode(FetchRequest.serializer(), body) ?: return err(400, "bad_request")
                val idx = index(folder)
                val tree = tree(folder)
                val (entry, stamp) = synchronized(idx) { idx.live(req.sha256.lowercase())?.let { it to idx.stamp(it.path) } }
                    ?: return err(404, "not_found")
                if (stamp == null || tree.stat(entry.path) != stamp) { syncNow(folderId); return err(409, "changed") }
                val length = req.length.coerceIn(0, Prism.CHUNK_SIZE)
                val bytes = tree.open(entry.path)?.use { input ->
                    var skip = req.offset
                    while (skip > 0) { val s = input.skip(skip); if (s <= 0) break; skip -= s }
                    val buf = ByteArray(length)
                    var n = 0
                    while (n < length) { val r = input.read(buf, n, length - n); if (r < 0) break; n += r }
                    if (n == length) buf else buf.copyOf(n)
                } ?: return err(404, "not_found")
                200 to bytes
            }
            else -> null
        }
    }

    // Sync

    private suspend fun syncFolder(folder: SyncFolder) = lock(folder.id).withLock {
        val idx = index(folder)
        val tree = tree(folder)
        setStatus(folder.id) { it.copy(phase = FolderStatus.Phase.SCANNING, message = null) }
        try {
            val changed = scan(folder, idx, tree)
            if (changed > 0 && folder.mode != FolderMode.receiveonly) poke(folder)
            val pending = mutableSetOf<String>()
            if (folder.mode != FolderMode.sendonly) {
                for (peerId in folder.peers) {
                    val peer = peers.peer(peerId) ?: continue
                    val client = client(peer)
                    if (client == null) { pending += peerId; continue }
                    pull(folder, idx, tree, peer, client)
                }
            }
            tree.purgeTrash()
            val live = synchronized(idx) { idx.all.filter { !it.deleted } }
            setStatus(folder.id) {
                it.copy(phase = FolderStatus.Phase.IDLE, files = live.size, bytes = live.sumOf { e -> e.size },
                    lastSync = System.currentTimeMillis(), pendingPeers = pending, current = null)
            }
        } catch (e: Exception) {
            setStatus(folder.id) { it.copy(phase = FolderStatus.Phase.ERROR, message = e.message ?: e.javaClass.simpleName, current = null) }
        } finally {
            save(folder.id, idx)
        }
    }

    private fun scan(folder: SyncFolder, idx: FolderIndex, tree: SafTree): Int {
        val files = tree.scan()
        val toHash = synchronized(idx) { idx.needsHash(files) }
        val hashes = HashMap<String, String>()
        for (f in toHash) {
            setStatus(folder.id) { it.copy(current = f.path) }
            tree.hash(f.path)?.let { hashes[f.path] = it }
        }
        return synchronized(idx) { idx.applyScan(files, hashes, folder.mode) }.size
    }

    private suspend fun pull(folder: SyncFolder, idx: FolderIndex, tree: SafTree, peer: Peer, client: PeerClient) {
        val seqs = synchronized(idx) { remoteSeq.getOrPut(folder.id) { mutableMapOf() } }
        while (true) {
            val since = seqs[peer.id] ?: 0
            val r = client.call("POST", "/v1/folders/${folder.id}/index", "", IndexRequest(since),
                IndexRequest.serializer(), IndexResponse.serializer())
            val page = r.value ?: if (r.status == 404) return else throw PrismException.BadResponse(r.status, r.error?.error)
            setStatus(folder.id) { it.copy(phase = FolderStatus.Phase.SYNCING) }
            for (remote in page.entries) {
                val path = PathRules.clean(remote.path) ?: continue
                apply(folder, idx, tree, client, remote.copy(path = path))
            }
            seqs[peer.id] = page.seq
            save(folder.id, idx)
            if (!page.more) return
        }
    }

    private suspend fun apply(folder: SyncFolder, idx: FolderIndex, tree: SafTree, client: PeerClient, remote: FileEntry) {
        val local = synchronized(idx) { idx[remote.path] }
        // A local edit we have not indexed yet must not be overwritten: rescan first.
        if (local != null && !local.deleted && tree.stat(remote.path) != synchronized(idx) { idx.stamp(remote.path) }) {
            throw IllegalStateException("「${remote.path}」刚被修改，下一轮再同步")
        }
        when (val a = SyncRules.decide(local, remote, identity.id, folder.mode)) {
            SyncAction.None -> Unit
            is SyncAction.Record -> synchronized(idx) { idx.applyRemote(a.entry, idx.stamp(a.entry.path)) }
            is SyncAction.Delete -> {
                tree.trash(a.entry.path)
                synchronized(idx) { idx.applyRemote(a.entry, null) }
            }
            is SyncAction.Fetch -> {
                val disk = download(folder, client, a.entry) { tmp -> tree.write(a.entry.path, tmp) }
                synchronized(idx) { idx.applyRemote(a.entry, disk) }
            }
            is SyncAction.Conflict -> {
                if (a.remoteWins) {
                    tree.rename(a.loser.path, a.conflictPath)
                    val disk = download(folder, client, a.winner) { tmp -> tree.write(a.winner.path, tmp) }
                    synchronized(idx) { idx.applyRemote(a.winner, disk) }
                } else {
                    download(folder, client, a.loser) { tmp -> tree.write(a.conflictPath, tmp) }
                    synchronized(idx) { idx.applyRemote(a.winner, idx.stamp(a.winner.path)) }
                }
                setStatus(folder.id) { it.copy(conflicts = it.conflicts + 1) }
                log("conflict", "「${folder.label}」有冲突", "${a.loser.path} 两边都改过，已保留两份")
            }
        }
    }

    /** Fetches [entry]'s content into a temp file, verifies it, and hands it to [place]. */
    private suspend fun <T> download(folder: SyncFolder, client: PeerClient, entry: FileEntry, place: (File) -> T): T {
        setStatus(folder.id) { it.copy(current = entry.path) }
        val tmp = File(context.cacheDir, "fetch-${entry.sha256}.part")
        try {
            RandomAccessFile(tmp, "rw").use { raf ->
                var offset = raf.length().coerceAtMost(entry.size)
                raf.seek(offset)
                while (offset < entry.size) {
                    val len = minOf(Prism.CHUNK_SIZE.toLong(), entry.size - offset).toInt()
                    val (code, bytes) = client.exchange("POST", "/v1/folders/${folder.id}/fetch", "",
                        Prism.json.encodeToString(FetchRequest.serializer(), FetchRequest(entry.sha256, offset, len)).toByteArray())
                    if (code != 200) {
                        val e = runCatching { Prism.json.decodeFromString(ErrorBody.serializer(), bytes.decodeToString()) }.getOrNull()
                        throw PrismException.BadResponse(code, e?.error)
                    }
                    if (bytes.isEmpty()) throw PrismException.BadResponse(code, "empty")
                    raf.write(bytes)
                    offset += bytes.size
                }
                raf.setLength(entry.size)
            }
            val hash = tmp.inputStream().use { SafTree.sha256(it) }
            if (hash != entry.sha256) throw PrismException.HashMismatch
            return place(tmp)
        } catch (e: PrismException.HashMismatch) {
            tmp.delete(); throw e
        } finally {
            if (tmp.length() >= entry.size) tmp.delete()
        }
    }

    private suspend fun poke(folder: SyncFolder) {
        for (id in folder.peers) {
            val p = peers.peer(id) ?: continue
            if (!discovery.isOnline(id)) continue
            scope.launch { runCatching { client(p)?.exchange("POST", "/v1/folders/${folder.id}/poke", "", "{}".toByteArray()) } }
        }
    }

    // Helpers

    private suspend fun client(peer: Peer): PeerClient? {
        val (host, port) = discovery.resolve(peer) ?: return null
        peers.updateAddress(peer.id, host, port)
        return PeerClient(peer, identity, host, port)
    }

    private fun lock(id: String) = synchronized(locks) { locks.getOrPut(id) { Mutex() } }

    private fun index(folder: SyncFolder): FolderIndex = synchronized(indexes) {
        indexes.getOrPut(folder.id) {
            val f = runCatching {
                Prism.json.decodeFromString(FolderIndexFile.serializer(), File(dir, "${folder.id}.json").readText())
            }.getOrDefault(FolderIndexFile())
            remoteSeq[folder.id] = f.remoteSeq.toMutableMap()
            FolderIndex(identity.id, f.entries, f.stamps)
        }
    }

    private fun tree(folder: SyncFolder): SafTree = synchronized(indexes) {
        trees.getOrPut(folder.id) { SafTree(context, Uri.parse(folder.uri)) }
    }

    private fun save(folderId: String, idx: FolderIndex) {
        val data = synchronized(idx) {
            FolderIndexFile(idx.all.toList(), idx.allStamps.toList(), synchronized(indexes) { remoteSeq[folderId]?.toMap() } ?: emptyMap())
        }
        val tmp = File(dir, "$folderId.json.tmp")
        tmp.writeText(Prism.json.encodeToString(FolderIndexFile.serializer(), data))
        tmp.renameTo(File(dir, "$folderId.json"))
    }

    private fun update(id: String, change: (SyncFolder) -> SyncFolder) =
        saveFolders(_folders.value.map { if (it.id == id) change(it) else it })

    @Synchronized private fun saveFolders(list: List<SyncFolder>) {
        _folders.value = list
        foldersFile.writeText(Prism.json.encodeToString(folderSer, list))
    }

    @Synchronized private fun saveInvites(list: List<FolderInvite>) {
        _invites.value = list
        invitesFile.writeText(Prism.json.encodeToString(inviteSer, list))
    }

    private fun setStatus(id: String, change: (FolderStatus) -> FolderStatus) =
        _status.update { it + (id to change(it[id] ?: FolderStatus())) }

    private fun <T> decode(ser: KSerializer<T>, body: ByteArray): T? =
        runCatching { Prism.json.decodeFromString(ser, body.decodeToString()) }.getOrNull()

    private fun <T> ok(value: T, ser: KSerializer<T>) = 200 to Prism.json.encodeToString(ser, value).toByteArray()
    private fun err(status: Int, error: String) = status to Prism.json.encodeToString(ErrorBody.serializer(), ErrorBody(error)).toByteArray()

    private fun <T> read(file: File, ser: KSerializer<List<T>>): List<T> =
        runCatching { Prism.json.decodeFromString(ser, file.readText()) }.getOrDefault(emptyList())

    companion object {
        const val INDEX_PAGE = 2000
    }
}
