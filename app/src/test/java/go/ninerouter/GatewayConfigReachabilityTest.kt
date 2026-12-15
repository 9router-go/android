package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the reachability row on the home screen is allowed to advertise.
 *
 * The row hands other devices the address of a gateway that has no login by
 * default, so its two failure shapes are both dangerous: a URL for a loopback
 * bind points phones at a connection that cannot succeed, and a wildcard bind
 * advertised as itself (`0.0.0.0`, `::`) is not a destination at all. The
 * wildcard case also has to come back with *this device's* address, which is
 * only observable through `localAddress` — a private function — so this pins
 * it by shape: whatever comes back must be a non-loopback IPv4, never the
 * bind the operator typed and never the loopback the address picker filters.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayConfigReachabilityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The prefs are shared with every other test class in the same JVM. */
    @After
    fun restoreDefaults() {
        GatewayConfig(context).reset(context)
    }

    private fun reachable(
        host: String,
        port: String = GatewayConfig.DEFAULT_PORT.toString(),
    ): String = GatewayConfig(context).apply {
        this.host = host
        this.port = port
    }.reachableFromNetwork()

    @Test
    fun `a loopback or blank bind advertises no address`() {
        // Blank, loopback by name and loopback by literal are all binds the
        // gateway only answers on this device: there is no LAN address, and a
        // row that invents one sends another device nowhere.
        assertEquals("", reachable(""))
        assertEquals("", reachable("   "))
        assertEquals("", reachable("\t"))
        assertEquals("", reachable("127.0.0.1"))
        assertEquals("", reachable("localhost"))
        assertEquals("", reachable("::1"))
    }

    @Test
    fun `a lan bind is advertised with its own address and port`() {
        assertEquals("http://192.168.1.42:20130/", reachable("192.168.1.42"))
        assertEquals("http://10.0.0.5:29999/", reachable("10.0.0.5", "29999"))
    }

    @Test
    fun `a wildcard bind is advertised with this device's own non-loopback ipv4`() {
        for (bind in listOf("0.0.0.0", "::", "*")) {
            val url = reachable(bind)
            assertTrue(
                "$bind is not a destination and must not be advertised as itself: $url",
                !url.contains(bind),
            )
            if (url.isNotEmpty()) {
                val host = URI(url).host
                assertTrue(
                    "$bind must advertise an IPv4 address, got $host",
                    InetAddress.getByName(host) is Inet4Address,
                )
                assertFalse(
                    "$bind must advertise a non-loopback address, got $host",
                    InetAddress.getByName(host).isLoopbackAddress,
                )
                assertTrue(
                    "the advertised url must carry the configured port: $url",
                    url.endsWith(":20130/"),
                )
            }
        }
    }
}