package io.github.ccch1mneyyy.dsh_app.runtime

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class GuestDnsTest {
    private fun addresses(vararg hosts: String) = hosts.map(InetAddress::getByName)
    private val wifi = addresses("10.42.0.53", "10.42.1.53")

    @Test fun dnsLessPrivateRouteVpnUsesThePhysicalNetworksDns() {
        val selected = GuestDns.select(emptyList(), { true }, { wifi })
        assertEquals(listOf("10.42.0.53", "10.42.1.53"), selected.servers)
        assertEquals(DnsNetworkRead.UNDERLYING, selected.source)
    }

    @Test fun explicitVpnDnsIsKeptEvenIfItLooksLikeTheOldFallback() {
        val selected = GuestDns.select(addresses("223.5.5.5"), { error("No split-route check needed") },
            { error("Do not query underlying network") })
        assertEquals(listOf("223.5.5.5"), selected.servers)
        assertEquals(DnsNetworkRead.READ, selected.source)
    }

    @Test fun fullTunnelOrUnknownNetworkDoesNotUseUnderlyingDns() {
        val selected = GuestDns.select(emptyList(), { false }, { error("Do not query underlying network") })
        assertTrue(selected.servers.isEmpty())
        assertEquals(DnsNetworkRead.EMPTY, selected.source)
    }

    @Test fun doesNotInventDnsForAnUnderlyingNetworkWithoutIt() {
        val selected = GuestDns.select(emptyList(), { true }, { emptyList() })
        assertTrue(selected.servers.isEmpty())
        assertEquals(DnsNetworkRead.EMPTY, selected.source)
    }

    @Test fun keepsOnlySupportedAddressesIpv4FirstWithoutAddingPublicDns() {
        val input = addresses("fe80::1", "2001:db8::53", "169.254.1.1", "10.42.0.53", "10.42.0.53", "10.42.1.53")
        val selected = GuestDns.select(input, { false }, { emptyList() })
        assertEquals(listOf("10.42.0.53", "10.42.1.53", input[1].hostAddress), selected.servers)
    }

    @Test fun privateRouteMustStayEntirelyWithinAPrivatePrefix() {
        fun privateRoute(host: String, prefix: Int) = GuestDns.isPrivateRoute(InetAddress.getByName(host), prefix)
        assertTrue(privateRoute("192.168.0.0", 16))
        assertTrue(privateRoute("10.8.0.0", 24))
        assertTrue(privateRoute("172.16.0.0", 12))
        assertTrue(privateRoute("fd00::", 8))
        assertFalse(privateRoute("192.168.0.0", 15))
        assertFalse(privateRoute("8.8.8.8", 32))
        assertFalse(privateRoute("0.0.0.0", 0))
        assertFalse(privateRoute("128.0.0.0", 1))
        assertFalse(privateRoute("::", 0))
    }
}
