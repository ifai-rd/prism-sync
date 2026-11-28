package app.prismsync.core

import android.net.Uri
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object Prism {
    const val SERVICE_TYPE = "_prismsync._tcp"
    const val DEFAULT_PORT = 53530
    const val PROTOCOL_VERSION = 1
    const val CHUNK_SIZE = 4 shl 20
    const val MANIFEST_BATCH = 500
    const val CLOCK_SKEW_SECONDS = 300L

    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }
}

@Serializable
enum class Platform {
    @SerialName("ios") IOS,
    @SerialName("android") ANDROID,
    @SerialName("macos") MACOS;

    val wire: String get() = name.lowercase()
    val label: String get() = when (this) { IOS -> "iPhone"; ANDROID -> "Android"; MACOS -> "Mac" }

    companion object {
        fun fromWire(s: String?): Platform? = entries.firstOrNull { it.wire == s }
    }
}

@Serializable
data class Peer(
    val id: String,
    val name: String,
    val platform: Platform,
    val pairKey: String,          // base64url
    val lastHost: String? = null,
    val lastPort: Int? = null,
    val pairedAt: Long = System.currentTimeMillis(),
) {
    val keys: PairKeys get() = PairKeys(B64Url.decode(pairKey)!!)
}

// Wire models (PROTOCOL.md §5)

@Serializable data class HelloResponse(val id: String, val name: String, val platform: Platform, val v: Int)
@Serializable data class PairRequest(val id: String, val name: String, val platform: Platform, val port: Int, val time: Long)
@Serializable data class PairResponse(val id: String, val name: String, val platform: Platform)

@Serializable
data class FileMeta(
    val sha256: String,
    val size: Long,
    val name: String,
    val kind: String,              // image | video | file
    val created: Long? = null,
    val modified: Long? = null,
    val album: String? = null,
    val rel: String? = null,
)

@Serializable data class ManifestRequest(val session: String, val files: List<FileMeta>)
@Serializable data class ManifestItem(val sha256: String, val state: String, val offset: Long? = null)
@Serializable data class ManifestResponse(val items: List<ManifestItem>)
@Serializable data class ChunkResponse(val received: Long)

@Serializable
data class CommitRequest(
    val name: String,
    val size: Long,
    val kind: String,
    val created: Long? = null,
    val modified: Long? = null,
    val album: String? = null,
    val rel: String? = null,
)

@Serializable data class CommitResponse(val state: String)
@Serializable data class SessionEndRequest(val session: String, val sent: Int, val skipped: Int, val failed: Int)
@Serializable data class ErrorBody(val error: String, val offset: Long? = null)

/** QR payload (PROTOCOL.md §3). */
data class PairingCode(
    val id: String,
    val name: String,
    val platform: Platform,
    val hosts: List<String>,
    val port: Int,
    val secret: ByteArray,
    val expires: Long,
) {
    fun toUrl(): String = Uri.Builder()
        .scheme("prismsync").authority("pair")
        .appendQueryParameter("v", "1")
        .appendQueryParameter("id", id)
        .appendQueryParameter("n", name)
        .appendQueryParameter("p", platform.wire)
        .appendQueryParameter("h", hosts.joinToString(","))
        .appendQueryParameter("port", port.toString())
        .appendQueryParameter("s", B64Url.encode(secret))
        .appendQueryParameter("e", expires.toString())
        .build().toString()

    companion object {
        fun parse(text: String): PairingCode {
            val uri = Uri.parse(text)
            if (uri.scheme != "prismsync" || uri.host != "pair" || uri.getQueryParameter("v") != "1") throw PrismException.InvalidPairingCode
            val secret = uri.getQueryParameter("s")?.let(B64Url::decode)
            val platform = Platform.fromWire(uri.getQueryParameter("p"))
            val port = uri.getQueryParameter("port")?.toIntOrNull()
            val expires = uri.getQueryParameter("e")?.toLongOrNull()
            val id = uri.getQueryParameter("id")
            if (secret == null || secret.size != 32 || platform == null || port == null || expires == null || id == null) {
                throw PrismException.InvalidPairingCode
            }
            return PairingCode(
                id = id, name = uri.getQueryParameter("n") ?: platform.label, platform = platform,
                hosts = uri.getQueryParameter("h").orEmpty().split(",").filter { it.isNotBlank() },
                port = port, secret = secret, expires = expires,
            )
        }
    }
}

sealed class PrismException(message: String) : Exception(message) {
    data object Crypto : PrismException("加密数据校验失败") { private fun readResolve(): Any = Crypto }
    data object Unauthorized : PrismException("对方不认识这台设备，请重新配对") { private fun readResolve(): Any = Unauthorized }
    data object PeerUnreachable : PrismException("找不到对方设备，请确认两台设备在同一 Wi-Fi 下且对方 App 已打开") { private fun readResolve(): Any = PeerUnreachable }
    data object HashMismatch : PrismException("文件校验失败（SHA-256 不一致）") { private fun readResolve(): Any = HashMismatch }
    data object InvalidPairingCode : PrismException("这不是 Prism Sync 的配对码") { private fun readResolve(): Any = InvalidPairingCode }
    data object PairingExpired : PrismException("配对码已过期，请让对方刷新后再扫") { private fun readResolve(): Any = PairingExpired }
    class BadResponse(val status: Int, detail: String?) : PrismException("对方返回错误 $status${detail?.let { "：$it" } ?: ""}")

    val isFatal: Boolean get() = this is Unauthorized || this is PeerUnreachable
}
