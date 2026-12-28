package go.ninerouter.app

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * One socket per upstream, not one per lookup (issue #549).
 *
 * [DnsProxy.ask] constructed and closed a DatagramSocket for every upstream
 * on every query — a bind on the tunnel's critical path for a
 * process-single forwarder that dials the same nameservers for hours. What
 * this pins: N lookups against one loopback upstream arrive as N datagrams
 * from ONE source port, because the forwarder holds the socket the resolver
 * sees instead of buying a new one per lookup.
 *
 * The lookups go through [DnsProxy.resolve] — the seam the defect lives in,
 * [ask] being its only socket user — rather than through the served port:
 * the forwarder's pool is static and shared with every other test in the
 * JVM, and a class that leaves parked forwards behind it (like
 * DnsProxyPoolBoundTest) would otherwise decide this test's verdict.
 *
 * The fake resolver echoes each query back. The echo is a valid answer to
 * [DnsProxy.dnsAnswerMatches] by construction — the transaction id and the
 * question are the query's own — so every lookup completes and the test
 * measures the source ports, not timeouts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DnsProxySocketTest {

    @Test
    fun `every query to one upstream leaves from the same source port`() {
        val resolver = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        val resolverAddress = resolver.localSocketAddress as InetSocketAddress
        val sourcePorts = Collections.synchronizedList(mutableListOf<Int>())
        val seen = CountDownLatch(QUERIES)
        val reader = Thread({
            val buffer = ByteArray(1024)
            while (true) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    resolver.receive(packet)
                } catch (_: IOException) {
                    return@Thread
                }
                sourcePorts += (packet.socketAddress as InetSocketAddress).port
                seen.countDown()
                runCatching {
                    resolver.send(
                        DatagramPacket(
                            packet.data,
                            packet.offset,
                            packet.length,
                            packet.socketAddress,
                        ),
                    )
                }
            }
        }, "fake-resolver").apply { isDaemon = true; start() }

        val proxy = DnsProxy(listOf(resolverAddress), timeoutMs = 2_000)
        try {
            val query = ByteArray(16) { 0x40 }
            repeat(QUERIES) { proxy.resolve(query) }
            assertTrue(
                "the resolver saw fewer than $QUERIES queries (got ${sourcePorts.size})",
                seen.await(30, TimeUnit.SECONDS),
            )
            val ports = sourcePorts.toList()
            assertEquals(
                "every query must leave from the one socket held for the upstream, " +
                    "not from a socket bought per lookup: $ports",
                1,
                ports.toSet().size,
            )
        } finally {
            proxy.stop()
            resolver.close()
            reader.interrupt()
        }
    }

    private companion object {
        /** Enough queries that a per-lookup bind cannot plausibly reuse a port. */
        const val QUERIES = 8
    }
}