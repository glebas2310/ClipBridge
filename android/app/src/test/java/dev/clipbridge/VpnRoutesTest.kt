package dev.clipbridge

import android.net.IpPrefix
import android.net.LinkProperties
import android.net.LinkAddress
import android.net.NetworkCapabilities
import android.net.RouteInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.IOException
import java.net.InetAddress
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VpnRoutesTest {
    private val wifi = ShadowNetwork.newInstance(7)
    private val pc = localAddress("192.168.12.10")

    private fun caps(vpn: Boolean) = ShadowNetworkCapabilities.newInstance().apply {
        val shadow = shadowOf(this)
        shadow.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        if (vpn) shadow.addTransportType(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun links(address: String) = LinkProperties().apply {
        // RouteInfo's framework constructor is absent from public SDK stubs.
        // Only create this test fixture on the Robolectric JVM.
        val prefix = IpPrefix(InetAddress.getByName(address.substringBefore('/')), address.substringAfter('/').toInt())
        val builder = RouteInfo::class.java.getConstructor(IpPrefix::class.java, InetAddress::class.java, String::class.java)
        addRoute(builder.newInstance(prefix, null, null))
    }

    @Test fun vpnInheritingWifiIsNeverClassifiedAsLan() {
        val routes = links("192.168.12.0/24")
        assertNull(lanPath(wifi, caps(true), routes, pc))
        assertEquals(LanPath(wifi, "Wi-Fi", 24), lanPath(wifi, caps(false), routes, pc))
    }

    @Test fun defaultRouteAndWrongSubnetAreNotLanCandidates() {
        assertNull(lanPath(wifi, caps(false), links("0.0.0.0/0"), pc))
        assertNull(lanPath(wifi, caps(false), links("192.168.13.0/24"), pc))
    }

    private fun withAddress(ip: String, prefix: Int) = LinkProperties().apply {
        val constructor = LinkAddress::class.java.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
        LinkProperties::class.java.getMethod("addLinkAddress", LinkAddress::class.java)
            .invoke(this, constructor.newInstance(InetAddress.getByName(ip), prefix))
    }

    @Test fun chooseWifiSourceFromAddressEvenWithoutRouteList() {
        val props = withAddress("192.168.12.12", 24)
        assertEquals(LanPath(wifi, "Wi-Fi", 24, localAddress("192.168.12.12")),
            lanPath(wifi, caps(false), props, pc))
        assertNull(lanPath(wifi, caps(true), props, pc))
        assertNull(lanPath(wifi, caps(false), props, localAddress("192.168.13.12")))
        assertNull(lanPath(wifi, caps(false), props, localAddress("192.168.12.12")))
    }

    @Test fun respectNonBytePrefixesAndNeverUseDefaultAsSource() {
        assertNotNull(lanPath(wifi, caps(false), withAddress("192.168.12.7", 28), pc))
        assertNull(lanPath(wifi, caps(false), withAddress("192.168.12.17", 28), pc))
        assertNull(lanPath(wifi, caps(false), withAddress("192.168.12.17", 0), pc))
    }

    @Test fun showOnlySafeCausesForFailedRoutes() {
        assertEquals("доступ запрещён системой", socketProblem(SecurityException("private")))
        assertEquals("истекло время ожидания", socketProblem(SocketTimeoutException("secret")))
        assertFalse(socketProblem(IOException("192.168.1.16 secret")).contains("secret"))
    }

    @Test fun bluetoothOnlyAfterOptInAndNeverForAnExplicitLanTarget() {
        val wifi = listOf("192.168.12.18")
        val lan = Destination(wifi.first())
        val radio = Destination("paired", true)
        assertEquals(listOf(lan), destinations(wifi, null, null, true))
        assertEquals(listOf(lan), destinations(wifi, null, "paired", false))
        assertEquals(listOf(radio), destinations(wifi, "paired", null, false))
        assertEquals(listOf(lan, radio), destinations(wifi, null, "paired", true))
        assertEquals(listOf(radio), destinations(emptyList(), null, "paired", true))
    }

    @Test fun preferMostSpecificRouteAndUseSystemOnPolicyFailure() {
        val broad = LanPath(ShadowNetwork.newInstance(8), "Ethernet", 16)
        val close = LanPath(wifi, "Wi-Fi", 24)
        val seen = mutableListOf<LanPath?>()
        val result = tryRoutes(listOf(broad, close)) {
            seen.add(it)
            if (it == close) throw SecurityException()
            if (it == broad) throw IOException()
            "system"
        }
        assertEquals("system", result)
        assertEquals(listOf(close, broad, null), seen)
    }

    @Test fun successfulLanDoesNotOpenAnotherSocket() {
        val route = LanPath(wifi, "Wi-Fi", 24)
        assertEquals("Wi-Fi", tryRoutes(listOf(route)) { it!!.transport })
        assertEquals("system", tryRoutes(emptyList()) { it?.transport ?: "system" })
    }

    @Test fun pinFailureIsTerminal() {
        var count = 0
        assertThrows(SSLHandshakeException::class.java) {
            tryRoutes<Unit>(listOf(LanPath(wifi, "Wi-Fi", 24))) {
                count++
                throw SSLHandshakeException("pin")
            }
        }
        assertEquals(1, count)
    }
}
