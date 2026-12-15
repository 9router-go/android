package go.ninerouter.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities

/**
 * The nameservers of the active network, as a comma-separated host:port list.
 *
 * The gateway is cross-compiled with CGO disabled, so its Go runtime has no
 * /etc/resolv.conf to read on Android and falls back to [::1]:53, where
 * nothing listens. Every outbound call then fails with "connection refused" —
 * a catalog sync, a provider request, a tunnel enable — and each one reports
 * itself as an unreachable upstream rather than as a missing nameserver.
 *
 * The app can ask the framework for the real servers; nothing else on the
 * device can hand the gateway's Go runtime an address it may dial. So the
 * app reads them and runs its own forwarder at them: [DnsProxy] listens on
 * 127.0.0.1 and the tunneller is told to use it with
 * `--dns-resolver-addrs 127.0.0.1:<port>`. Nothing exports these to the
 * gateway as an environment variable — grep over the gateway tree finds no
 * DNS_SERVERS reader, so the variable never worked as a resolver seam.
 *
 * Returns an empty string when there is no active network or the framework
 * reports no servers, which leaves the gateway on its stdlib default rather
 * than pointing it at a bogus address.
 */
fun activeDnsServers(context: Context): String {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return ""
    val network = cm.activeNetwork ?: return ""
    val caps = cm.getNetworkCapabilities(network) ?: return ""
    // A VPN or a restricted network may be the active one without offering
    // internet access; its DNS is either private or absent, and pointing the
    // gateway at it would break the public providers instead of fixing them.
    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return ""
    val links: LinkProperties = cm.getLinkProperties(network) ?: return ""
    return formatDnsServers(links.dnsServers.mapNotNull { it.hostAddress })
}

/**
 * Formats resolved host addresses as the forwarder's upstream list.
 *
 * An IPv6 literal is bracketed (`[addr]:53`): its own colons would otherwise
 * read as the port separator, and the value the forwarder receives would
 * parse as `[fd00:53` or nothing at all.
 *
 * A host that reports no address is skipped — an empty token parses as a
 * resolver listening on "", which dials nowhere.
 */
internal fun formatDnsServers(hosts: List<String>): String =
    hosts.filter { it.isNotBlank() }
        .joinToString(",") { if (it.contains(':')) "[$it]:53" else "$it:53" }
