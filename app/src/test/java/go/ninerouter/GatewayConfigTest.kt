package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.net.URI
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The URL [GatewayConfig.dashboardUrl] builds for every client and for the
 * dashboard WebView's first load.
 *
 * `java.net.URI` is the reader that decides whether the URL can be used at
 * all: `URI("http://::1:20130/").getHost()` is `null`, so an unbracketed IPv6
 * literal — or a whitespace host, or a bare `*` — produces a URL every
 * `URI`-based caller draws a blank host from. The gateway binds whatever the
 * operator typed, and `::1` and `*` are both spellings a device legitimately
 * reports, so the URL has to carry a destination for them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayConfigTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The prefs are shared with every other test class in the same JVM. */
    @After
    fun restoreDefaults() {
        GatewayConfig(context).reset(context)
    }

    private fun urlFor(host: String, port: String = GatewayConfig.DEFAULT_PORT.toString()): String =
        GatewayConfig(context).apply {
            this.host = host
            this.port = port
        }.dashboardUrl()

    /**
     * The defect, one row per host a device actually reports: every URL must
     * parse to a host. `::1` used to produce `http://::1:20130/` (null host),
     * a whitespace host threw `URISyntaxException`, and `*` produced a bare
     * star.
     */
    @Test
    fun `every bind host the operator can set produces a url with a host`() {
        val hosts = listOf(
            "127.0.0.1",
            "localhost",
            "::1",
            "0.0.0.0",
            "::",
            "*",
            "  ",
            "\t",
            "192.168.1.9",
            "fe80::1",
        )
        for (host in hosts) {
            val url = urlFor(host)
            assertNotNull("host \"$host\" produced $url with no host", URI(url).host)
        }
    }

    /**
     * A wildcard or loopback bind is not a destination: the app always talks
     * to its own gateway, so all three spellings resolve to loopback rather
     * than to an arbitrary local address.
     */
    @Test
    fun `wildcard and loopback binds resolve to 127001`() {
        for (host in listOf("0.0.0.0", "::", "*", "::1", "", "  ", "\t")) {
            val url = urlFor(host)
            assertEquals(
                "host \"$host\" must reach loopback",
                "127.0.0.1",
                URI(url).host,
            )
            assertTrue("host \"$host\" produced $url", url.startsWith("http://127.0.0.1:20130/"))
        }
    }

    /**
     * A host the operator typed with room around it is the same host, and the
     * port is the one that was set rather than the default.
     */
    @Test
    fun `a real host is trimmed and keeps the configured port`() {
        val url = urlFor("  192.168.1.9  ", "20131")
        assertEquals("http://192.168.1.9:20131/", url)
        assertEquals("192.168.1.9", URI(url).host)
    }

    /**
     * `localhost` is a destination, so it is left alone: rewriting it would
     * put a different spelling in front of the operator than the one the
     * settings screen shows.
     */
    @Test
    fun `localhost is kept as typed`() {
        assertEquals("localhost", URI(urlFor("localhost")).host)
    }

    /**
     * The remaining IPv6 literals are bracketed, which is the only spelling
     * `URI` accepts for one.
     */
    @Test
    fun `an ipv6 literal is bracketed`() {
        val url = urlFor("fe80::1")
        assertEquals("http://[fe80::1]:20130/", url)
        assertEquals("[fe80::1]", URI(url).host)
    }
}