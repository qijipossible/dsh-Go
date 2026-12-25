// SPDX-FileCopyrightText: 2026 Fei2411 and the DS Bot contributors
// SPDX-License-Identifier: Apache-2.0
// See THIRD_PARTY_NOTICES.md.
package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress

/** DNS for the guest runtime, not a change to Android's network or routing. */
internal object GuestDns {
    internal data class Selection(val servers: List<String>, val source: DnsNetworkRead)

    fun sync(context: Context, rootfs: File): DnsConfigReport = sync(rootfs, {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        selectAndroidDns(cm)
    }, Os::rename)

    private fun selectAndroidDns(cm: ConnectivityManager): Selection {
        val active = cm.activeNetwork
        val properties = cm.getLinkProperties(active)
        return select(
            properties?.dnsServers.orEmpty(),
            isPrivateRouteVpn = {
                val routes = properties?.routes.orEmpty()
                val isVpn = active != null &&
                    cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                isVpn && !hasStrictPrivateDns(properties) && routes.isNotEmpty() && routes.all {
                        isPrivateRoute(it.destination.address, it.destination.prefixLength)
                    }
            },
            underlyingDns = { underlyingDns(cm) },
        )
    }

    @Suppress("DEPRECATION") // Public snapshot API; only used for a private-route VPN with no DNS.
    private fun underlyingDns(cm: ConnectivityManager): List<InetAddress> {
        val network = cm.allNetworks.filter { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@filter false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.singleOrNull() ?: return emptyList()
        val properties = cm.getLinkProperties(network) ?: return emptyList()
        // Do not turn a strict Private DNS configuration into plain DNS.
        return if (hasStrictPrivateDns(properties)) emptyList() else properties.dnsServers
    }

    private fun hasStrictPrivateDns(properties: LinkProperties?): Boolean =
        Build.VERSION.SDK_INT >= 28 && properties?.privateDnsServerName != null

    internal fun select(
        defaultDns: List<InetAddress>,
        isPrivateRouteVpn: () -> Boolean,
        underlyingDns: () -> List<InetAddress>,
    ): Selection {
        // A VPN's explicit DNS is policy, even if those addresses are unreachable or
        // look like public resolvers. Only a DNS-less, private-route VPN can fall back.
        val underlying = defaultDns.isEmpty() && isPrivateRouteVpn()
        val servers = (if (underlying) underlyingDns() else defaultDns)
            .filterNot { it.isLinkLocalAddress }
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .mapNotNull { it.hostAddress?.substringBefore('%') }.distinct().take(3)
        return Selection(servers, when {
            servers.isEmpty() -> DnsNetworkRead.EMPTY
            underlying -> DnsNetworkRead.UNDERLYING
            else -> DnsNetworkRead.READ
        })
    }

    internal fun isPrivateRoute(address: InetAddress, prefixLength: Int): Boolean {
        val octets = address.address
        val first = octets[0].toInt() and 0xff
        return if (address is Inet4Address) {
            val second = octets[1].toInt() and 0xff
            (first == 10 && prefixLength >= 8) ||
                (first == 172 && second in 16..31 && prefixLength >= 12) ||
                (first == 192 && second == 168 && prefixLength >= 16)
        } else {
            (first and 0xfe) == 0xfc && prefixLength >= 7
        }
    }

    internal fun sync(rootfs: File, discover: () -> Selection, replace: (String, String) -> Unit): DnsConfigReport {
        val config = try {
            discover()
        } catch (_: Exception) {
            Selection(emptyList(), DnsNetworkRead.FAILED)
        }
        // An unavailable network snapshot must not clobber the last resolver file.
        if (config.servers.isEmpty()) return DnsConfigReport(DnsConfigOutcome.SKIPPED, emptyList(), networkRead = config.source)
        return writeResolvConf(rootfs, config.servers, replace).copy(networkRead = config.source)
    }

    internal fun writeResolvConf(
        rootfs: File,
        servers: List<String>,
        replace: (String, String) -> Unit,
    ): DnsConfigReport {
        val requested = servers.take(3).toList()
        val text = buildString {
            appendLine("# written by dsh-app from the device's active network")
            servers.forEach { appendLine("nameserver $it") }
            appendLine("options ${DnsConfigReport.OPTIONS}")
        }
        var stage = DnsConfigStage.PREPARE
        try {
            val etc = File(rootfs, "etc")
            if (!etc.isDirectory && !etc.mkdirs() && !etc.isDirectory) throw IOException("Cannot prepare resolver directory")
            val target = File(etc, "resolv.conf")
            stage = DnsConfigStage.READ
            if (target.isFile && target.readText() == text) return DnsConfigReport(DnsConfigOutcome.UNCHANGED, requested)
            // Swapped in whole while DSH runs; also replaces a symlink (e.g. to systemd-resolved) with a plain file.
            val temp = File(etc, ".resolv.conf.dsh-tmp")
            stage = DnsConfigStage.WRITE
            temp.writeText(text)
            stage = DnsConfigStage.REPLACE
            replace(temp.path, target.path)
            return DnsConfigReport(DnsConfigOutcome.WRITTEN, requested)
        } catch (e: Exception) {
            val error = when (e) {
                is ErrnoException -> DnsConfigError.NATIVE
                is SecurityException -> DnsConfigError.SECURITY
                is IOException -> DnsConfigError.IO
                else -> DnsConfigError.OTHER
            }
            return DnsConfigReport(DnsConfigOutcome.FAILED, requested, stage, error, (e as? ErrnoException)?.errno)
        }
    }
}
