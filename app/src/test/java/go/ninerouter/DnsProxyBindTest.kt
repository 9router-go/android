package go.ninerouter.app

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a taken preferred port costs the tunnel.
 *
 * [DnsProxy] bound only the fixed [DnsProxy.PORT] and let a `BindException`
 * fail [DnsProxy.start] out of its `runCatching`, so a second forwarder on
 * the device — this app's own restart on a `TIME_WAIT` the kernel keeps, or
 * another app's mDNS listener — left `ensureRunning` reporting 0 and
 * `GatewayLaunch` omitting `TUNNEL_DNS_RESOLVER_ADDRS`. `cloudflared` then
 * dialled `[::1]:53` again, which is the silent failure the class's port
 * contract already names ("0 until start has bound one ... which is the same
 * thing bind(null) asks for").
 *
 * What this pins: the preferred port is asked for first, and a collision
 * falls back to the ephemeral port instead of failing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DnsProxyBindTest {

    @Test
    fun `a taken preferred port still binds an ephemeral one`() {
        val taken = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), DnsProxy.PORT))
        val proxy = DnsProxy(emptyList())
        try {
            val port = proxy.start().getOrThrow()

            assertTrue(
                "start() must hand the consumer a usable port when ${DnsProxy.PORT} is taken",
                port > 0,
            )
            assertNotEquals(
                "start() must fall back to a port other than the taken ${DnsProxy.PORT}",
                DnsProxy.PORT,
                port,
            )
        } finally {
            taken.close()
            proxy.stop()
        }
    }
}