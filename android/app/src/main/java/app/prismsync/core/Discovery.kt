package app.prismsync.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

data class NearbyDevice(val id: String, val name: String, val platform: Platform, val host: String, val port: Int)

/** DNS-SD advertise + browse for `_prismsync._tcp` (PROTOCOL.md §2). */
@Suppress("DEPRECATION")
class Discovery(context: Context, private val identity: DeviceIdentity) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val _nearby = MutableStateFlow<List<NearbyDevice>>(emptyList())
    val nearby: StateFlow<List<NearbyDevice>> = _nearby

    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val resolving = AtomicBoolean(false)
    private val serviceIds = HashMap<String, String>()    // service name -> device id

    fun advertise(port: Int) {
        unadvertise()
        val info = NsdServiceInfo().apply {
            serviceName = identity.name
            serviceType = Prism.SERVICE_TYPE
            setPort(port)
            setAttribute("id", identity.id)
            setAttribute("p", Platform.ANDROID.wire)
            setAttribute("v", Prism.PROTOCOL_VERSION.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        // Throws SecurityException when the local network permission was denied (Android 17+).
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            registration = listener
        } catch (_: SecurityException) {}
    }

    fun unadvertise() {
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
    }

    fun startBrowsing() {
        if (discovery != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { discovery = null }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                resolveQueue.add(info)
                resolveNext()
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                val id = synchronized(serviceIds) { serviceIds.remove(info.serviceName) } ?: return
                _nearby.value = _nearby.value.filterNot { it.id == id }
            }
        }
        try {
            nsd.discoverServices(Prism.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            discovery = listener
        } catch (_: SecurityException) {}
    }

    fun stopBrowsing() {
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
        _nearby.value = emptyList()
    }

    /** Android < 14 can only resolve one service at a time. */
    private fun resolveNext() {
        if (!resolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll() ?: run { resolving.set(false); return }
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = done()
            override fun onServiceResolved(info: NsdServiceInfo) {
                val id = info.attributes["id"]?.decodeToString()?.lowercase()
                val host = info.host?.let { if (it is Inet4Address) it.hostAddress else it.hostAddress?.substringBefore('%') }
                if (id != null && id != identity.id && host != null) {
                    val device = NearbyDevice(id, info.serviceName,
                        Platform.fromWire(info.attributes["p"]?.decodeToString()) ?: Platform.IOS, host, info.port)
                    synchronized(serviceIds) { serviceIds[info.serviceName] = id }
                    _nearby.value = (_nearby.value.filterNot { it.id == id } + device).sortedBy { it.name }
                }
                done()
            }
            private fun done() {
                resolving.set(false)
                resolveNext()
            }
        })
    }

    fun isOnline(peerId: String) = _nearby.value.any { it.id == peerId }

    /**
     * Bonjour first, then the address stored at pairing time. Each candidate is probed with
     * /v1/hello, because NSD can hand back an address this device cannot route to (VPN,
     * several interfaces, a virtual network) and then the stored one must win.
     */
    suspend fun resolve(peer: Peer): Pair<String, Int>? {
        _nearby.value.firstOrNull { it.id == peer.id }?.let {
            if (answers(peer, it.host, it.port)) return it.host to it.port
        }
        val host = peer.lastHost ?: return null
        val port = peer.lastPort ?: return null
        return if (answers(peer, host, port)) host to port else null
    }

    private suspend fun answers(peer: Peer, host: String, port: Int): Boolean =
        PeerClient.hello(host, port)?.id.equals(peer.id, ignoreCase = true)

    companion object {
        /** Local IPv4 addresses on Wi-Fi / Ethernet for the pairing QR code. */
        fun localIpv4(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("eth") || it.name.startsWith("ap")) }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())
    }
}
