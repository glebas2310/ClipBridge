@file:Suppress("DEPRECATION")

package dev.clipbridge

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.system.ErrnoException
import android.system.OsConstants
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
internal data class LanPath(
    val network: Network, val transport: String, val prefix: Int, val source: Inet4Address? = null
)

private fun sameSubnet(src: Inet4Address, dest: Inet4Address, prefix: Int): Boolean {
    if (prefix !in 1..32) return false
    val difference = ByteBuffer.wrap(src.address).int xor ByteBuffer.wrap(dest.address).int
    return (difference ushr (32 - prefix)) == 0
}

// A VPN may inherit the transport flags of the underlying Wi-Fi network.
// Choose only an on-link route and never change the process default or VPN policy.
internal fun lanPath(
    network: Network,
    caps: NetworkCapabilities,
    links: LinkProperties,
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
    // Some Android network views expose the interface prefix before the route list.
    val source = links.linkAddresses.filter {
        val host = it.address as? Inet4Address
        host != null && !host.isLoopbackAddress && !host.isAnyLocalAddress && host != destination &&
            sameSubnet(host, destination, it.prefixLength)
    }.maxByOrNull { it.prefixLength }
    val prefix = links.routes.filter {
        !it.isDefaultRoute && it.gateway?.isAnyLocalAddress != false && it.matches(destination)
    }.maxOfOrNull { it.destination.prefixLength } ?: source?.prefixLength ?: return null
    return LanPath(network, type, prefix, source?.address as? Inet4Address)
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

internal class NetworkIssue(val report: String) : IOException("LAN connection failed")

// Avoid displaying exception messages, which may contain addresses or certificate details.
internal fun socketProblem(e: Exception): String {
    val code = generateSequence<Throwable>(e) { it.cause }.take(6)
        .filterIsInstance<ErrnoException>().firstOrNull()?.errno
    return when {
        e is SecurityException || code == OsConstants.EACCES || code == OsConstants.EPERM -> "доступ запрещён системой"
        e is SocketTimeoutException || code == OsConstants.ETIMEDOUT -> "истекло время ожидания"
        e is NoRouteToHostException || code == OsConstants.EHOSTUNREACH || code == OsConstants.ENETUNREACH -> "нет маршрута"
        code == OsConstants.ECONNREFUSED -> "порт недоступен"
        code == OsConstants.ECONNRESET -> "соединение сброшено"
        else -> "соединение прервано"
    }
}

internal fun dial(app: Context, discovery: Discovery, ip: String, pin: String?, cancelled: AtomicBoolean): Route {
    val address = localAddress(ip)
    val networks = app.getSystemService(ConnectivityManager::class.java)
    val paths = discovery.paths(address)
    val vpn = networks.vpnActive()
    val report = mutableListOf<String>()
    if (paths.isEmpty()) report += "Не найден прямой маршрут по локальной сети"
    return tryRoutes(paths) { path ->
        if (cancelled.get()) throw InterruptedException()
        // The destination is a validated LAN literal. Do not ask a Java SOCKS proxy
        // to resolve it. OS-level VPN and network permission checks still apply.
        val raw = Socket(Proxy.NO_PROXY)
        val name = path?.transport ?: if (vpn) "Сеть приложения (VPN)" else "Сеть приложения"
        var stage = "выбор сети"
        try {
            path?.network?.bindSocket(raw)
            path?.source?.let { raw.bind(InetSocketAddress(it, 0)) }
            raw.tcpNoDelay = true
            stage = "TCP $PORT"
            raw.connect(InetSocketAddress(address, PORT), 3000)
            if (cancelled.get()) throw InterruptedException()
            stage = "TLS"
            Route(secureChannel(raw, ip, pin), name)
        } catch (e: Exception) {
            runCatching { raw.close() }
            if (e is InterruptedException || e is SSLHandshakeException || e is LinkFailure) throw e
            report += "$name · $stage · ${socketProblem(e)}"
            if (path == null) throw NetworkIssue(report.joinToString("\n"))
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
    // A VPN can remain the default network while the underlying Wi-Fi changes.
    private val local = ConcurrentHashMap<Network, LinkProperties>()
    private val localChanges = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (local.put(network, linkProperties) != linkProperties) routesChanged()
        }
        override fun onLost(network: Network) {
            if (local.remove(network) != null) routesChanged()
        }
    }

    fun paths(destination: Inet4Address): List<LanPath> {
        val visible = runCatching { connectivity.allNetworks.toList() }.getOrDefault(emptyList())
        return (local.keys.toTypedArray().asList() + visible).distinct().mapNotNull { network ->
            // One disappearing network must not invalidate the other candidates.
            runCatching {
                val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
                val links = local[network] ?: connectivity.getLinkProperties(network) ?: return@mapNotNull null
                lanPath(network, caps, links, destination)
            }.getOrNull()
        }
    }

    private val changes = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = routesChanged()
        override fun onLost(network: Network) = routesChanged()
    }

    fun start() = scheduler.execute {
        enabled = true
        scoped = true
        runCatching { connectivity.registerDefaultNetworkCallback(changes) }
        runCatching { connectivity.registerNetworkCallback(localRequest(), localChanges) }
        search()
    }

    fun stop() = scheduler.execute {
        enabled = false
        runCatching { connectivity.unregisterNetworkCallback(changes) }
        runCatching { connectivity.unregisterNetworkCallback(localChanges) }
        local.clear()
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
