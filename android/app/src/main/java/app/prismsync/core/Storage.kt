package app.prismsync.core

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** This install's identity (PROTOCOL.md §1). */
class DeviceIdentity(private val context: Context) {
    private val prefs = context.getSharedPreferences("prism", Context.MODE_PRIVATE)

    val id: String = prefs.getString("deviceId", null) ?: UUID.randomUUID().toString().lowercase().also {
        prefs.edit().putString("deviceId", it).apply()
    }

    var name: String
        get() = prefs.getString("deviceName", null)
            ?: Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            ?: "${Build.MANUFACTURER} ${Build.MODEL}"
        set(value) = prefs.edit().putString("deviceName", value).apply()
}

/** Encrypts small blobs with an AES key that never leaves the Android Keystore. */
object Vault {
    private const val ALIAS = "prism-vault"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return cipher.iv + cipher.doFinal(plain)
    }

    fun decrypt(data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        return cipher.doFinal(data, 12, data.size - 12)
    }
}

/** Paired devices, encrypted at rest. */
class PeerStore(context: Context) {
    private val file = File(context.filesDir, "peers.bin")
    private val serializer = ListSerializer(Peer.serializer())
    private val _peers = MutableStateFlow(load())
    val peers: StateFlow<List<Peer>> = _peers

    fun peer(id: String): Peer? = _peers.value.firstOrNull { it.id == id }

    @Synchronized
    fun upsert(peer: Peer) {
        _peers.value = _peers.value.filterNot { it.id == peer.id } + peer
        save()
    }

    @Synchronized
    fun updateAddress(id: String, host: String, port: Int) {
        val p = peer(id) ?: return
        if (p.lastHost == host && p.lastPort == port) return
        upsert(p.copy(lastHost = host, lastPort = port))
    }

    @Synchronized
    fun remove(id: String) {
        _peers.value = _peers.value.filterNot { it.id == id }
        save()
    }

    private fun load(): List<Peer> = runCatching {
        Prism.json.decodeFromString(serializer, Vault.decrypt(file.readBytes()).decodeToString())
    }.getOrDefault(emptyList())

    private fun save() {
        val tmp = File(file.parentFile, "peers.bin.tmp")
        tmp.writeBytes(Vault.encrypt(Prism.json.encodeToString(serializer, _peers.value).toByteArray()))
        tmp.renameTo(file)
    }
}

/** Hashes a peer has confirmed, so later runs skip them locally (PROTOCOL.md §6). */
class ConfirmedStore(context: Context, peerId: String) {
    private val file = File(File(context.filesDir, "confirmed").apply { mkdirs() }, "$peerId.json")
    private val serializer = SetSerializer(String.serializer())
    val hashes: MutableSet<String> = runCatching {
        Prism.json.decodeFromString(serializer, file.readText()).toMutableSet()
    }.getOrDefault(mutableSetOf())
    private var dirty = 0

    fun add(sha: String) {
        hashes.add(sha)
        if (++dirty >= 25) save()
    }

    fun save() {
        dirty = 0
        file.writeText(Prism.json.encodeToString(serializer, hashes))
    }

    companion object {
        fun reset(context: Context, peerId: String) {
            File(File(context.filesDir, "confirmed"), "$peerId.json").delete()
        }
    }
}
