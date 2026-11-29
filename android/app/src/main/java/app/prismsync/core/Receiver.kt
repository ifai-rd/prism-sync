package app.prismsync.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.RandomAccessFile

sealed interface ReceiveEvent {
    data class Paired(val peer: Peer) : ReceiveEvent
    data class FileStored(val name: String, val size: Long, val from: String, val kind: String) : ReceiveEvent
    data class ChunkReceived(val from: String, val name: String?, val bytes: Long) : ReceiveEvent
    data class SessionEnded(val from: String, val sent: Int, val skipped: Int, val failed: Int) : ReceiveEvent
}

@Serializable
data class ReceivedEntry(
    val sha256: String,
    val name: String,
    val size: Long,
    val location: String,      // content:// URI
    val from: String,
    val kind: String,
    val storedAt: Long,
)

/** Receiving side of the protocol (PROTOCOL.md §4–5). Files land in MediaStore. */
class Receiver(
    private val context: Context,
    private val identity: DeviceIdentity,
    private val peers: PeerStore,
    private val onEvent: (ReceiveEvent) -> Unit,
) {
    /** Handles `/v1/folders/...` (PROTOCOL.md §9). Returns null for paths it does not own. */
    var folderHandler: (suspend (method: String, parts: List<String>, body: ByteArray, peer: Peer) -> Pair<Int, ByteArray>?)? = null

    private val partsDir = File(context.filesDir, "parts").apply { mkdirs() }
    private val indexFile = File(context.filesDir, "received-index.json")
    private val indexSerializer = ListSerializer(ReceivedEntry.serializer())
    private val index: MutableMap<String, ReceivedEntry> = runCatching {
        Prism.json.decodeFromString(indexSerializer, indexFile.readText()).associateBy { it.sha256 }.toMutableMap()
    }.getOrDefault(mutableMapOf())
    private val nonces = LinkedHashMap<String, Long>()
    private val pendingNames = HashMap<String, String>()

    @Volatile private var pairing: Triple<ByteArray, Long, Boolean>? = null   // secret, expires, used

    @Synchronized
    fun newPairingSecret(ttlSeconds: Long = 300): Pair<ByteArray, Long> {
        val secret = randomBytes(32)
        val expires = System.currentTimeMillis() / 1000 + ttlSeconds
        pairing = Triple(secret, expires, false)
        return secret to expires
    }

    @Synchronized
    fun recentEntries(limit: Int = 300): List<ReceivedEntry> =
        index.values.sortedByDescending { it.storedAt }.take(limit)

    /** Drops index rows whose file the user deleted, so they can be backed up again. */
    @Synchronized
    fun pruneIndex() {
        val gone = index.values.filter { e ->
            runCatching {
                context.contentResolver.query(Uri.parse(e.location), arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                    ?.use { it.count == 0 } ?: true
            }.getOrDefault(true)
        }
        if (gone.isNotEmpty()) {
            gone.forEach { index.remove(it.sha256) }
            saveIndex()
        }
    }

    suspend fun handle(req: HttpServer.Request): HttpServer.Response = when {
        req.method == "GET" && req.path == "/v1/hello" ->
            HttpServer.Response.json(200, HelloResponse(identity.id, identity.name, Platform.ANDROID, Prism.PROTOCOL_VERSION))
        req.method == "POST" && req.path == "/v1/pair" -> handlePair(req)
        !req.path.startsWith("/v1/") ->
            HttpServer.Response.json(if (req.path.startsWith("/v")) 426 else 404, ErrorBody("unsupported_version"))
        else -> handleAuthenticated(req)
    }

    private fun handlePair(req: HttpServer.Request): HttpServer.Response {
        val body = runCatching { Prism.json.decodeFromString(PairRequest.serializer(), req.body.decodeToString()) }.getOrNull()
        val now = System.currentTimeMillis() / 1000
        val secret: ByteArray
        synchronized(this) {
            val p = pairing
            if (p == null || p.third || now > p.second) return HttpServer.Response.json(410, ErrorBody("pairing_code_expired"))
            val proof = req.header("x-prism-proof")
            if (body == null || kotlin.math.abs(body.time - now) > Prism.CLOCK_SKEW_SECONDS || proof == null ||
                !constantTimeEquals(proof, PairingProof.initiator(p.first, body.id, body.time))
            ) return HttpServer.Response.json(401, ErrorBody("bad_proof"))
            pairing = p.copy(third = true)
            secret = p.first
        }
        body!!
        val key = PairKeys.derivePairKey(secret, body.id, identity.id)
        val peer = Peer(body.id.lowercase(), body.name, body.platform, B64Url.encode(key), req.remoteHost, body.port)
        peers.upsert(peer)
        onEvent(ReceiveEvent.Paired(peer))
        return HttpServer.Response.json(200, PairResponse(identity.id, identity.name, Platform.ANDROID)).also {
            it.headers["X-Prism-Proof"] = PairingProof.responder(secret, identity.id, body.id)
        }
    }

    private suspend fun handleAuthenticated(req: HttpServer.Request): HttpServer.Response {
        val peer = req.header("x-prism-device")?.lowercase()?.let(peers::peer)
            ?: return HttpServer.Response.json(401, ErrorBody("unknown_device"))
        val keys = peer.keys
        val time = req.header("x-prism-time")
        val nonce = req.header("x-prism-nonce")
        val sig = req.header("x-prism-sig")
        val now = System.currentTimeMillis() / 1000
        if (time == null || nonce == null || sig == null || nonce.length < 16 ||
            kotlin.math.abs((time.toLongOrNull() ?: 0) - now) > Prism.CLOCK_SKEW_SECONDS ||
            !keys.verify(PairKeys.requestCanonical(req.method, req.target, time, nonce, req.body), sig)
        ) return HttpServer.Response.json(401, ErrorBody("bad_signature"))

        synchronized(nonces) {
            val cutoff = now - 600
            nonces.entries.removeAll { it.value < cutoff }
            if (nonces.containsKey(nonce)) return HttpServer.Response.json(401, ErrorBody("replay"))
            nonces[nonce] = now
        }

        val plain = try {
            if (req.body.isEmpty()) ByteArray(0) else keys.open(req.body, req.path)
        } catch (e: Exception) {
            return HttpServer.Response.json(400, ErrorBody("bad_seal"))
        }

        val parts = req.path.trim('/').split('/')
        val (status, out) = (if (parts.getOrNull(1) == "folders") folderHandler?.invoke(req.method, parts, plain, peer) else null)
            ?: route(req, plain, peer).let { it.first to it.second.toByteArray() }
        val sealed = keys.seal(out, req.path)
        return HttpServer.Response(status, mutableMapOf("Content-Type" to "application/x-prism-sealed"), sealed).also {
            it.headers["X-Prism-Sig"] = keys.sign(PairKeys.responseCanonical(nonce, status, sealed))
        }
    }

    private inline fun <reified T> ok(status: Int, value: T): Pair<Int, String> =
        status to Prism.json.encodeToString(kotlinx.serialization.serializer<T>(), value)

    private fun err(status: Int, error: String, offset: Long? = null) = ok(status, ErrorBody(error, offset))

    private suspend fun route(req: HttpServer.Request, body: ByteArray, peer: Peer): Pair<Int, String> {
        val parts = req.path.trim('/').split('/')
        return when {
            req.method == "POST" && parts == listOf("v1", "manifest") -> {
                val m = runCatching { Prism.json.decodeFromString(ManifestRequest.serializer(), body.decodeToString()) }.getOrNull()
                    ?: return err(400, "bad_manifest")
                if (m.files.size > Prism.MANIFEST_BATCH) return err(400, "bad_manifest")
                val items = synchronized(this) {
                    m.files.map { f ->
                        val sha = f.sha256.lowercase()
                        if (index.containsKey(sha)) ManifestItem(sha, "have")
                        else { pendingNames[sha] = f.name; ManifestItem(sha, "need", partFile(sha).length()) }
                    }
                }
                ok(200, ManifestResponse(items))
            }

            req.method == "PUT" && parts.size == 3 && parts[1] == "blob" -> {
                val sha = parts[2].lowercase()
                val offset = req.query["offset"]?.toLongOrNull()
                if (!isSha(sha) || offset == null) return err(400, "bad_request")
                synchronized(lockFor(sha)) {
                    val f = partFile(sha)
                    val current = f.length()
                    if (offset != current) return err(409, "offset_mismatch", current)
                    RandomAccessFile(f, "rw").use { raf -> raf.seek(current); raf.write(body) }
                    onEvent(ReceiveEvent.ChunkReceived(peer.name, pendingNames[sha], body.size.toLong()))
                    ok(200, ChunkResponse(current + body.size))
                }
            }

            req.method == "POST" && parts.size == 4 && parts[1] == "blob" && parts[3] == "commit" -> {
                val sha = parts[2].lowercase()
                val meta = runCatching { Prism.json.decodeFromString(CommitRequest.serializer(), body.decodeToString()) }.getOrNull()
                if (!isSha(sha) || meta == null) return err(400, "bad_request")
                synchronized(lockFor(sha)) {
                    if (index.containsKey(sha)) return ok(200, CommitResponse("stored"))
                    val f = partFile(sha)
                    if (f.length() != meta.size) return err(409, "incomplete", f.length())
                    if (Hashing.sha256Hex(f) != sha) {
                        f.delete()
                        return err(422, "hash_mismatch")
                    }
                    val uri = try { store(f, meta, peer) } catch (e: Exception) { return err(500, "store_failed: ${e.message}") }
                    f.delete()
                    synchronized(this) {
                        index[sha] = ReceivedEntry(sha, meta.name, meta.size, uri.toString(), peer.name, meta.kind, System.currentTimeMillis())
                        pendingNames.remove(sha)
                        saveIndex()
                    }
                    onEvent(ReceiveEvent.FileStored(meta.name, meta.size, peer.name, meta.kind))
                    ok(200, CommitResponse("stored"))
                }
            }

            req.method == "POST" && parts == listOf("v1", "session", "end") -> {
                runCatching { Prism.json.decodeFromString(SessionEndRequest.serializer(), body.decodeToString()) }.getOrNull()?.let {
                    onEvent(ReceiveEvent.SessionEnded(peer.name, it.sent, it.skipped, it.failed))
                }
                ok(200, CommitResponse("ok"))
            }

            else -> err(404, "not_found")
        }
    }

    /**
     * Images and videos go to DCIM/Prism Sync/<sender>/ (visible in the gallery, date taken preserved);
     * everything else goes to Download/Prism Sync/<sender>/<rel>/.
     */
    private fun store(file: File, meta: CommitRequest, peer: Peer): Uri {
        val resolver = context.contentResolver
        val sender = peer.name.replace(Regex("[/\\\\:*?\"<>|]"), "_").ifBlank { "Unknown" }
        val ext = meta.name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) { "heic" -> "image/heic"; "heif" -> "image/heif"; "mov" -> "video/quicktime"; else -> null }
        val rel = safeRelativePath(meta.rel)

        val (collection, relativePath, mimeType) = when (meta.kind) {
            "image" -> Triple(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                "${Environment.DIRECTORY_DCIM}/Prism Sync/$sender", mime ?: "image/*")
            "video" -> Triple(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                "${Environment.DIRECTORY_DCIM}/Prism Sync/$sender", mime ?: "video/*")
            else -> Triple(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                "${Environment.DIRECTORY_DOWNLOADS}/Prism Sync/$sender" + (rel?.let { "/$it" } ?: ""), mime ?: "application/octet-stream")
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, meta.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            meta.created?.let {
                put(MediaStore.MediaColumns.DATE_TAKEN, it)
            }
            meta.modified?.let { put(MediaStore.MediaColumns.DATE_MODIFIED, it / 1000) }
        }
        val uri = resolver.insert(collection, values) ?: error("MediaStore insert failed")
        try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out, 1 shl 20) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }

    private val locks = HashMap<String, Any>()
    private fun lockFor(sha: String) = synchronized(locks) { locks.getOrPut(sha) { Any() } }
    private fun partFile(sha: String) = File(partsDir, "$sha.part")
    private fun isSha(s: String) = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }

    private fun saveIndex() {
        val tmp = File(indexFile.parentFile, "received-index.json.tmp")
        tmp.writeText(Prism.json.encodeToString(indexSerializer, index.values.toList()))
        tmp.renameTo(indexFile)
    }
}

fun safeRelativePath(rel: String?): String? {
    if (rel.isNullOrBlank()) return null
    val parts = rel.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
        .map { it.replace(Regex("[\\\\:*?\"<>|]"), "_") }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("/")
}
