package go.ninerouter.app

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * A burst of DNS queries does not buy one thread per packet.
 *
 * [DnsProxy] served each datagram on a cached pool, so `cloudflared` dialling
 * a resolver set in parallel when a tunnel joins created one thread per query,
 * none of them reclaimed - the proxy's own `stop()` closed the socket without
 * touching the pool. The forwarder now runs a fixed pool and drops a query it
 * cannot start.
 *
 * The proof is the thread count, not a behaviour: fifty queries are fired at an
 * upstream that answers nothing, so every forward is parked in its four-second
 * timeout and the pool is holding at its bound rather than growing. The
 * upstream socket is closed in `finally`, which makes the parked forwards fail
 * immediately instead of riding out the timeout one queue at a time.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DnsProxyPoolBoundTest {

    @Test
    fun `fifty queries leave at most the pool's bound worth of threads`() {
        // An upstream that answers nothing: a socket bound to a port this test
        // never reads from.
        val blackhole = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        val proxy = DnsProxy(
            listOf(
                InetSocketAddress(InetAddress.getByName("127.0.0.1"), blackhole.localPort),
            ),
        )
        val port = proxy.start().getOrThrow()
        val client = DatagramSocket()
        try {
            val query = ByteArray(32) { 0x40 }
            repeat(50) {
                client.send(
                    DatagramPacket(
                        query,
                        query.size,
                        InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
                    ),
                )
            }

            assertTrue(
                "the forwarder held $peak live pool threads for 50 concurrent queries, " +
                    "which is one thread per packet",
                peak <= POOL_BOUND,
            )
        } finally {
            blackhole.close()
            client.close()
            proxy.stop()
        }
    }

    /** The most live `pool-*` threads seen while the burst is in flight. */
    private val peak: Int
        get() {
            val end = System.currentTimeMillis() + 1_500
            var highest = 0
            while (System.currentTimeMillis() < end) {
                highest = maxOf(highest, livePoolThreads())
                Thread.sleep(25)
            }
            return highest
        }

    private fun livePoolThreads(): Int =
        Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("pool-") }

    private companion object {
        /** The bound [DnsProxy] runs its forwards under. */
        const val POOL_BOUND = 4
    }
}