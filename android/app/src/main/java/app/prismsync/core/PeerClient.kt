package app.prismsync.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** Talks to one paired peer (PROTOCOL.md §4–5). */
class PeerClient(private val peer: Peer, private val me: DeviceIdentity, val host: String, val port: Int) {
    private val keys = peer.keys
    private val base = if (host.contains(':')) "http://[$host]:$port" else "http://$host:$port"

    data class Result<T>(val status: Int, val value: T?, val error: ErrorBody?)

    suspend fun <Req, Res> call(method: String, path: String, query: String = "", body: Req, reqSer: KSerializer<Req>, resSer: KSerializer<Res>): Result<Res> =
        callRaw(method, path, query, Prism.json.encodeToString(reqSer, body).toByteArray(), resSer)

    suspend fun <Res> callRaw(method: String, path: String, query: String, plaintext: ByteArray, resSer: KSerializer<Res>): Result<Res> {
        val (code, plain) = exchange(method, path, query, plaintext)
        return if (code in 200..299) Result(code, Prism.json.decodeFromString(resSer, plain.decodeToString()), null)
        else Result(code, null, runCatching { Prism.json.decodeFromString(ErrorBody.serializer(), plain.decodeToString()) }.getOrNull())
    }

    /** One signed, sealed round trip. Returns the status and the opened response body. */
    suspend fun exchange(method: String, path: String, query: String, plaintext: ByteArray): Pair<Int, ByteArray> =
        withContext(Dispatchers.IO) {
            val target = if (query.isEmpty()) path else "$path?$query"
            val sealed = keys.seal(plaintext, path)
            val time = (System.currentTimeMillis() / 1000).toString()
            val nonce = B64Url.encode(randomBytes(16))
            val request = Request.Builder()
                .url(base + target)
                .method(method, sealed.toRequestBody(SEALED))
                .header("X-Prism-Device", me.id)
                .header("X-Prism-Time", time)
                .header("X-Prism-Nonce", nonce)
                .header("X-Prism-Sig", keys.sign(PairKeys.requestCanonical(method, target, time, nonce, sealed)))
                .build()
            http.newCall(request).execute().use { resp ->
                val data = resp.body?.bytes() ?: ByteArray(0)
                val sig = resp.header("X-Prism-Sig")
                if (sig == null || !keys.verify(PairKeys.responseCanonical(nonce, resp.code, data), sig)) {
                    if (resp.code == 401) throw PrismException.Unauthorized
                    throw PrismException.BadResponse(resp.code, data.take(200).toByteArray().decodeToString())
                }
                resp.code to (if (data.isEmpty()) ByteArray(0) else keys.open(data, path))
            }
        }

    suspend fun manifest(session: String, files: List<FileMeta>): List<ManifestItem> {
        val r = call("POST", "/v1/manifest", "", ManifestRequest(session, files), ManifestRequest.serializer(), ManifestResponse.serializer())
        return r.value?.items ?: throw PrismException.BadResponse(r.status, r.error?.error)
    }

    /** Uploads from `offset`, then commits. `open` must return a fresh stream positioned at 0. */
    suspend fun upload(meta: FileMeta, startOffset: Long, open: () -> InputStream, progress: (Long) -> Unit) {
        var offset = startOffset
        var restarted = false
        while (true) {
            coroutineContext.ensureActive()
            if (offset < meta.size) {
                open().use { input ->
                    input.skipFully(offset)
                    val buf = ByteArray(Prism.CHUNK_SIZE)
                    while (offset < meta.size) {
                        coroutineContext.ensureActive()
                        val n = input.readFully(buf)
                        if (n <= 0) break
                        val chunk = if (n == buf.size) buf else buf.copyOf(n)
                        val r = callRaw("PUT", "/v1/blob/${meta.sha256}", "offset=$offset", chunk, ChunkResponse.serializer())
                        when {
                            r.value != null -> { progress(r.value.received - offset); offset = r.value.received }
                            r.status == 409 && r.error?.offset != null -> { offset = r.error.offset; return@use }
                            else -> throw PrismException.BadResponse(r.status, r.error?.error)
                        }
                    }
                }
                if (offset < meta.size) continue
            }
            val commit = CommitRequest(meta.name, meta.size, meta.kind, meta.created, meta.modified, meta.album, meta.rel)
            val r = call("POST", "/v1/blob/${meta.sha256}/commit", "", commit, CommitRequest.serializer(), CommitResponse.serializer())
            if (r.value != null) return
            if (r.status == 422 && !restarted) { restarted = true; offset = 0; continue }
            if (r.status == 409 && r.error?.offset != null) { offset = r.error.offset; continue }
            throw if (r.status == 422) PrismException.HashMismatch else PrismException.BadResponse(r.status, r.error?.error)
        }
    }

    suspend fun endSession(end: SessionEndRequest) {
        runCatching { call("POST", "/v1/session/end", "", end, SessionEndRequest.serializer(), CommitResponse.serializer()) }
    }

    companion object {
        private val SEALED = "application/x-prism-sealed".toMediaType()
        private val JSON = "application/json".toMediaType()
        val http: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

        suspend fun hello(host: String, port: Int): HelloResponse? = withContext(Dispatchers.IO) {
            val base = if (host.contains(':')) "http://[$host]:$port" else "http://$host:$port"
            runCatching {
                http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()
                    .newCall(Request.Builder().url("$base/v1/hello").build()).execute().use {
                        if (it.code != 200) null else Prism.json.decodeFromString(HelloResponse.serializer(), it.body!!.string())
                    }
            }.getOrNull()
        }

        /** Initiator side of pairing: we scanned `code`. */
        suspend fun pair(code: PairingCode, me: DeviceIdentity, localPort: Int): Peer = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis() / 1000
            if (now > code.expires) throw PrismException.PairingExpired
            val body = Prism.json.encodeToString(PairRequest.serializer(), PairRequest(me.id, me.name, Platform.ANDROID, localPort, now))
            var last: Exception = PrismException.PeerUnreachable
            for (host in code.hosts) {
                val base = if (host.contains(':')) "http://[$host]:${code.port}" else "http://$host:${code.port}"
                val req = Request.Builder().url("$base/v1/pair")
                    .post(body.toRequestBody(JSON))
                    .header("X-Prism-Proof", PairingProof.initiator(code.secret, me.id, now))
                    .build()
                try {
                    http.newCall(req).execute().use { resp ->
                        if (resp.code == 410) throw PrismException.PairingExpired
                        val text = resp.body?.string().orEmpty()
                        if (resp.code != 200) throw PrismException.BadResponse(resp.code, text)
                        val info = Prism.json.decodeFromString(PairResponse.serializer(), text)
                        val proof = resp.header("X-Prism-Proof")
                        if (!info.id.equals(code.id, ignoreCase = true) || proof == null ||
                            !constantTimeEquals(proof, PairingProof.responder(code.secret, info.id, me.id))
                        ) throw PrismException.Crypto
                        val key = PairKeys.derivePairKey(code.secret, me.id, info.id)
                        return@withContext Peer(info.id.lowercase(), info.name, info.platform, B64Url.encode(key), host, code.port)
                    }
                } catch (e: PrismException) {
                    throw e
                } catch (e: Exception) {
                    last = e
                }
            }
            throw last
        }
    }
}

private fun InputStream.skipFully(n: Long) {
    var left = n
    while (left > 0) {
        val s = skip(left)
        if (s <= 0) { if (read() < 0) return; left-- } else left -= s
    }
}

private fun InputStream.readFully(buf: ByteArray): Int {
    var off = 0
    while (off < buf.size) {
        val r = read(buf, off, buf.size - off)
        if (r < 0) break
        off += r
    }
    return off
}
