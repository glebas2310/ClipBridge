@file:Suppress("DEPRECATION")

package dev.clipbridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import java.io.IOException
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLHandshakeException

/** Accept literal unicast IPv4 only. Neither discovery nor the QR reader needs external DNS. */
internal fun localAddress(ip: String): Inet4Address {
    val parts = ip.split('.')
    require(parts.size == 4 && parts.all { p ->
        p.length in 1..3 && p.all { it in '0'..'9' } && p.toInt() <= 255
    })
    val addr = InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray()) as Inet4Address
    require(addr.isSiteLocalAddress || addr.isLinkLocalAddress)
    return addr
}

internal data class Route(val wire: Wire, val transport: String)
internal data class LanPath(val network: Network, val transport: String, val prefix: Int)

// A VPN may inherit the transport flags of the underlying Wi-Fi network.
// Choose only an on-link route and never change the process default or VPN policy.
internal fun lanPath(
    network: Network,
    caps: NetworkCapabilities,
    links: android.net.LinkProperties,
    destination: Inet4Address
): LanPath? {
    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null
    val type = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "Bluetooth PAN"
        else -> return null
    }
    val prefix = links.routes.filter {
        !it.isDefaultRoute && it.gateway?.isAnyLocalAddress != false && it.matches(destination)
    }.maxOfOrNull { it.destination.prefixLength } ?: return null
    return LanPath(network, type, prefix)
}

internal fun ConnectivityManager.vpnActive(): Boolean = runCatching {
    activeNetwork?.let { getNetworkCapabilities(it) }?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
}.getOrDefault(false)

// If the OS disallows binding to a LAN socket, let its normal routing policy handle
// the connection. Neither path may weaken the TLS certificate or pairing checks.
internal fun <T> tryRoutes(paths: List<LanPath>, connect: (LanPath?) -> T): T {
    for (path in paths.sortedByDescending { it.prefix }.take(2)) {
        try {
            return connect(path)
        } catch (e: SSLHandshakeException) {
            throw e
        } catch (e: LinkFailure) {
            throw e
        } catch (_: IOException) {
            // The selected interface may have disappeared since enumeration.
        } catch (_: SecurityException) {
            // A managed device may limit per-socket bindings.
        }
    }
    return connect(null)
}

internal fun dial(app: Context, ip: String, pin: String?, cancelled: AtomicBoolean): Route {
    val address = localAddress(ip)
    val networks = app.getSystemService(ConnectivityManager::class.java)
    val paths = runCatching {
        networks.allNetworks.mapNotNull { network ->
            val caps = networks.getNetworkCapabilities(network) ?: return@mapNotNull null
            val links = networks.getLinkProperties(network) ?: return@mapNotNull null
            lanPath(network, caps, links, address)
        }
    }.getOrDefault(emptyList())
    return tryRoutes(paths) { path ->
        if (cancelled.get()) throw InterruptedException()
        val raw = Socket()
        try {
            path?.network?.bindSocket(raw)
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(address, PORT), 2500)
            if (cancelled.get()) throw InterruptedException()
            val tls = CertificatePin(pin).context().socketFactory.createSocket(raw, ip, PORT, true) as SSLSocket
            tls.enabledProtocols = tls.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            tls.soTimeout = 6500
            tls.startHandshake()
            val wire = Wire(tls) { raw.close() }
            if (pin != null && pin != wire.pin) throw LinkFailure("Отпечаток ПК не совпадает")
            val transport = path?.transport ?: if (networks.vpnActive()) "Системный маршрут · VPN" else "Локальная сеть"
            Route(wire, transport)
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }
}

private fun localRequest() = NetworkRequest.Builder()
    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
    .addTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH)
    .build()

/** NSD on API 26 supports only one concurrent resolve. Confine the queue and listeners
 * to the scheduler; older phones get a short multicast lease only while searching. */
internal class Discovery(
    private val app: Context,
    private val scheduler: ScheduledExecutorService,
    private val changed: (Map<String, String>) -> Unit,
    private val routesChanged: () -> Unit
) {
    private val manager = app.getSystemService(NsdManager::class.java)
    private val found = linkedMapOf<String, List<String>>()
    private val waiting = ArrayDeque<NsdServiceInfo>()
    private var listener: NsdManager.DiscoveryListener? = null
    private var resolving: NsdServiceInfo? = null
    private var lease: WifiManager.MulticastLock? = null
    private var enabled = false
    private var scoped = true
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val changes = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = routesChanged()
        override fun onLost(network: Network) = routesChanged()
    }

    fun start() = scheduler.execute {
        enabled = true
        scoped = true
        runCatching { connectivity.registerDefaultNetworkCallback(changes) }
        search()
    }

    fun stop() = scheduler.execute {
        enabled = false
        runCatching { connectivity.unregisterNetworkCallback(changes) }
        listener?.let { runCatching { manager?.stopServiceDiscovery(it) } }
        listener = null
        waiting.clear()
        resolving = null
        found.clear()
        release()
        changed(emptyMap())
    }

    private fun release() {
        runCatching { lease?.takeIf { it.isHeld }?.release() }
        lease = null
    }

    private fun report() {
        val entries = linkedMapOf<String, String>()
        found.forEach { (service, addresses) ->
            val name = service.replace(Regex("-[0-9a-f]{6}$"), "")
                .replace(Regex("[\\p{Cc}\\p{Cf}]"), "").trim().take(60)
            addresses.forEach { entries[it] = name }
        }
        changed(entries)
    }

    private fun search() {
        if (listener != null || !enabled || manager == null) return
        runCatching {
            lease = app.getSystemService(WifiManager::class.java)?.createMulticastLock("ClipBridge:nsd")
            lease?.acquire()
            scheduler.schedule({ release() }, 15, TimeUnit.SECONDS)
        }

        val useRequest = Build.VERSION.SDK_INT >= 33 && scoped
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) = failed()
            override fun onStartDiscoveryFailed(type: String, code: Int) = failed()
            override fun onStopDiscoveryFailed(type: String, code: Int) = failed()
            private fun failed() = scheduler.execute {
                if (listener === this) {
                    listener = null
                    release()
                    if (useRequest) scoped = false
                    scheduler.schedule({ search() }, if (useRequest) 1L else 30L, TimeUnit.SECONDS)
                }
            }

            override fun onServiceFound(service: NsdServiceInfo) = scheduler.execute {
                if (listener === this && waiting.size < 24 && found.size < 24) {
                    waiting.addLast(service)
                    resolve()
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) = scheduler.execute {
                if (listener === this) {
                    waiting.removeAll { it.serviceName == service.serviceName }
                    found.remove(service.serviceName)
                    report()
                }
            }
        }
        listener = discovery
        runCatching {
            if (Build.VERSION.SDK_INT >= 33 && useRequest) {
                manager.discoverServices("_clipbridge._tcp.", NsdManager.PROTOCOL_DNS_SD,
                    localRequest(), scheduler, discovery)
            } else {
                manager.discoverServices("_clipbridge._tcp.", NsdManager.PROTOCOL_DNS_SD, discovery)
            }
        }.onFailure { discovery.onStartDiscoveryFailed("", 0) }
    }

    private fun resolve() {
        if (resolving != null || manager == null || !enabled) return
        val service = waiting.pollFirst() ?: return
        resolving = service
        val resolver = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) = finish(null)
            override fun onServiceResolved(info: NsdServiceInfo) = finish(info)
            private fun finish(info: NsdServiceInfo?) = scheduler.execute {
                if (resolving !== service) return@execute
                resolving = null
                if (info?.port == PORT) {
                    val hosts = if (android.os.Build.VERSION.SDK_INT >= 34) info.hostAddresses
                        else listOfNotNull(info.host)
                    val ips = hosts.filterIsInstance<Inet4Address>().filter {
                        it.isSiteLocalAddress || it.isLinkLocalAddress
                    }.mapNotNull { it.hostAddress }.distinct().take(16)
                    if (ips.isNotEmpty()) {
                        found[service.serviceName] = ips
                        report()
                    }
                }
                resolve()
            }
        }
        runCatching { manager.resolveService(service, resolver) }
            .onFailure { resolver.onResolveFailed(service, 0) }
    }
}
