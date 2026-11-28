package app.prismsync.core

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** base64url without padding (RFC 4648 §5). */
object B64Url {
    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun decode(s: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(s) }.getOrNull()
}

private val random = SecureRandom()
fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

object Hashing {
    fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(1 shl 20).use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().hex()
    }

    fun sha256Hex(input: java.io.InputStream): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val buf = ByteArray(1 shl 20)
        input.use {
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
                size += n
            }
        }
        return md.digest().hex() to size
    }
}

private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
    // An empty HMAC key is equivalent to an all-zero key of block size; javax rejects empty keys.
    val k = if (key.isEmpty()) ByteArray(32) else key
    return Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(k, "HmacSHA256")) }.doFinal(data)
}

/** RFC 5869 HKDF-SHA256. */
fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
    val prk = hmac(salt, ikm)
    val out = ByteArray(length)
    var t = ByteArray(0)
    var pos = 0
    var counter = 1
    while (pos < length) {
        t = hmac(prk, t + info + byteArrayOf(counter.toByte()))
        val n = minOf(t.size, length - pos)
        System.arraycopy(t, 0, out, pos, n)
        pos += n
        counter++
    }
    return out
}

fun constantTimeEquals(a: String, b: String): Boolean =
    MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

/** Keys derived from a pairing (PROTOCOL.md §3–4). */
class PairKeys(pairKey: ByteArray) {
    private val auth = hkdf(pairKey, ByteArray(0), "prism-auth".toByteArray())
    private val enc = hkdf(pairKey, ByteArray(0), "prism-enc".toByteArray())

    fun seal(plaintext: ByteArray, path: String): ByteArray {
        val nonce = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(enc, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(path.toByteArray())
        return nonce + cipher.doFinal(plaintext)
    }

    fun open(sealed: ByteArray, path: String): ByteArray {
        require(sealed.size >= 28) { "sealed body too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(enc, "AES"), GCMParameterSpec(128, sealed, 0, 12))
        cipher.updateAAD(path.toByteArray())
        return cipher.doFinal(sealed, 12, sealed.size - 12)
    }

    fun sign(canonical: String): String = B64Url.encode(hmac(auth, canonical.toByteArray()))

    fun verify(canonical: String, signature: String): Boolean = constantTimeEquals(sign(canonical), signature)

    companion object {
        fun derivePairKey(secret: ByteArray, idA: String, idB: String): ByteArray {
            val ids = listOf(idA.lowercase(), idB.lowercase()).sorted().joinToString("|")
            return hkdf(secret, ids.toByteArray(), "prism-pair-v1".toByteArray())
        }

        fun requestCanonical(method: String, pathWithQuery: String, time: String, nonce: String, body: ByteArray) =
            "$method\n$pathWithQuery\n$time\n$nonce\n${Hashing.sha256Hex(body)}"

        fun responseCanonical(requestNonce: String, status: Int, body: ByteArray) =
            "resp\n$requestNonce\n$status\n${Hashing.sha256Hex(body)}"
    }
}

object PairingProof {
    fun initiator(secret: ByteArray, initiatorId: String, time: Long) = mac(secret, "pair\n$initiatorId\n$time")
    fun responder(secret: ByteArray, responderId: String, initiatorId: String) = mac(secret, "paired\n$responderId\n$initiatorId")
    private fun mac(secret: ByteArray, msg: String) = B64Url.encode(hmac(secret, msg.toByteArray()))
}
