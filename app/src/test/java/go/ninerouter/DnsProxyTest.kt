package go.ninerouter.app

import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two decisions [DnsProxies] makes about its upstreams.
 *
 * The forwarder binds a socket and serves it on a thread, and no JVM does that
 * honestly — but the *decision* (which nameservers the network reports, and
 * whether they differ from the ones the live forwarder dials) is arithmetic, so
 * it is a pure function and the effects stay with the device-only caller, the
 * same split `execFallback` makes for the start path (§7).
 *
 * What these pin: a forwarder that captured the resolvers of the network it
 * started on and keeps them for the life of the process. A phone that moves
 * from WiFi to cellular hands a running tunnel `connection refused` on every
 * `cloudflared` lookup, which reads as a broken tunnel rather than as the
 * forwarder's real cause (§4.3).
 */
class DnsProxyTest {

    /** Built the way [parseUpstreams] builds them, so the comparison is real. */
    private fun upstream(host: String, port: Int = 53) =
        InetSocketAddress(InetAddress.getByName(host), port)

    @Test
    fun `the same resolver set is not a refresh`() {
        assertFalse(
            needsRefresh(
                current = listOf(upstream("10.0.0.1"), upstream("10.0.0.2")),
                cached = listOf(upstream("10.0.0.1"), upstream("10.0.0.2")),
            ),
        )
    }

    @Test
    fun `the same resolvers in another order are still not a refresh`() {
        // The framework lists the resolvers of one network in its own order; a
        // reorder is the same set, and refreshing on it would swap the
        // forwarder's upstreams for no reason at every call.
        assertFalse(
            needsRefresh(
                current = listOf(upstream("10.0.0.2"), upstream("10.0.0.1")),
                cached = listOf(upstream("10.0.0.1"), upstream("10.0.0.2")),
            ),
        )
    }

    @Test
    fun `a resolver the new network added is a refresh`() {
        assertTrue(
            needsRefresh(
                current = listOf(upstream("10.0.0.1"), upstream("10.0.0.2")),
                cached = listOf(upstream("10.0.0.1")),
            ),
        )
    }

    @Test
    fun `a resolver the new network dropped is a refresh`() {
        assertTrue(
            needsRefresh(
                current = listOf(upstream("10.0.0.1")),
                cached = listOf(upstream("10.0.0.1"), upstream("10.0.0.2")),
            ),
        )
    }

    @Test
    fun `a resolver that moved to another port is a refresh`() {
        // Dropping the port, as the old inline parse did, meant the forwarder
        // dialled 53 for a resolver the network reported elsewhere: a timeout,
        // which is not distinguishable from an unreachable nameserver.
        assertTrue(
            needsRefresh(
                current = listOf(upstream("10.0.0.1", 5353)),
                cached = listOf(upstream("10.0.0.1", 53)),
            ),
        )
    }

    @Test
    fun `a comma separated list keeps every resolver and its port`() {
        assertEquals(
            listOf(upstream("10.0.0.1"), upstream("10.0.0.2", 5353)),
            parseUpstreams("10.0.0.1:53,10.0.0.2:5353"),
        )
    }

    @Test
    fun `whitespace separates the list as a comma does`() {
        // The framework writes commas; the same value typed or pasted by an
        // operator arrives with spaces, tabs and newlines in it.
        assertEquals(
            listOf(upstream("10.0.0.1"), upstream("10.0.0.2")),
            parseUpstreams("10.0.0.1:53\t10.0.0.2:53\n"),
        )
        assertEquals(
            listOf(upstream("10.0.0.1"), upstream("10.0.0.2")),
            parseUpstreams("10.0.0.1 10.0.0.2"),
        )
    }

    @Test
    fun `a resolver with no port is read on 53`() {
        assertEquals(
            listOf(upstream("10.0.0.1")),
            parseUpstreams("10.0.0.1"),
        )
    }

    @Test
    fun `garbage reads as no resolver at all`() {
        assertTrue(parseUpstreams("").isEmpty())
        assertTrue(parseUpstreams("   ").isEmpty())
        assertTrue(parseUpstreams(",, ,").isEmpty())
        assertTrue(parseUpstreams("dns.example.com:53").isEmpty())
        assertTrue(parseUpstreams("300.0.0.1:53").isEmpty())
        assertTrue(parseUpstreams("10.0.0.1:notaport").isEmpty())
    }

    @Test
    fun `a malformed entry is dropped, not the whole list`() {
        assertEquals(
            listOf(upstream("10.0.0.1")),
            parseUpstreams("10.0.0.1:53, dns.example.com, 10.0.0.2:notaport"),
        )
    }

    @Test
    fun `an ipv6 resolver survives the format the app now emits`() {
        // filterIsInstance<Inet4Address> dropped every IPv6 nameserver; on a
        // v6-only network the list came back empty and the gateway fell back
        // to [::1]:53, the refusal the file header documents.
        assertEquals(
            "8.8.8.8:53,[fd00::1]:53",
            formatDnsServers(listOf("8.8.8.8", "fd00::1")),
        )
        assertEquals(
            listOf(upstream("8.8.8.8"), upstream("fd00::1")),
            parseUpstreams(formatDnsServers(listOf("8.8.8.8", "fd00::1"))),
        )
    }

    @Test
    fun `a bracketed v6 literal keeps its port and defaults to 53`() {
        assertEquals(
            listOf(upstream("fd00::1", 5353)),
            parseUpstreams("[fd00::1]:5353"),
        )
        assertEquals(
            listOf(upstream("2001:db8::1")),
            parseUpstreams("[2001:db8::1]"),
        )
    }

    @Test
    fun `a non-literal in brackets is dropped, not resolved over the network`() {
        assertTrue(parseUpstreams("[fd00:gggg::1]:53").isEmpty())
        assertTrue(parseUpstreams("[dns.example.com]:53").isEmpty())
        assertTrue(parseUpstreams("[::ffff:1.2.3.4]:53").isEmpty())
        assertTrue(parseUpstreams("[fe80::1%wlan0]:53").isEmpty())
        assertTrue(parseUpstreams("[fd00::1]:notaport").isEmpty())
        assertTrue(parseUpstreams("[fd00::1").isEmpty())
        // A bare v6 token: its own colons would parse as the port separator.
        assertTrue(parseUpstreams("fd00::1").isEmpty())
    }
}