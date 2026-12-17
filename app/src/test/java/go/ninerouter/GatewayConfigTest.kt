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
 * The app always dials its own gateway, and the network security config
 * permits cleartext for `127.0.0.1` and `localhost` only
 * (`res/xml/network_security_config.xml`): any other spelling in the URL -
 * a configured LAN address, an IPv6 literal, a wildcard - is a URL every
 * native call and the WebView's first load fails on with "cleartext traffic
 * not permitted". The gateway binds whatever the operator typed, and both a
 * LAN address and `::1` are spellings a device legitimately reports, so every
 * host that is not a loopback spelling has to be rewritten here rather than
 * at the call sites. The address shown to other devices is
 * [GatewayConfig.reachableFromNetwork]'s job, not this one.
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
     *
     * The host itself is rewritten: the app only ever dials its own gateway
     * over loopback, and the cleartext policy refuses any other spelling.
     * What this pins is that the trim and the configured port survive that
     * rewrite.
     */
    @Test
    fun `a real host is trimmed and keeps the configured port`() {
        val url = urlFor("  192.168.1.9  ", "20131")
        assertEquals("http://127.0.0.1:20131/", url)
        assertEquals("127.0.0.1", URI(url).host)
    }

    /**
     * `localhost` is a destination the cleartext policy permits, so it is left
     * alone: rewriting it would put a different spelling in front of the
     * operator than the one the settings screen shows.
     */
    @Test
    fun `localhost is kept as typed`() {
        assertEquals("localhost", URI(urlFor("localhost")).host)
    }

    /**
     * The migration: no screen writes the host key any more, so a value still
     * stored is a leftover from an older version - a wildcard bind the
     * settings card cannot show or undo. Constructing the config clears it,
     * and both readers then answer the default loopback bind the UI does
     * produce: the stored host reads back as [GatewayConfig.DEFAULT_HOST] and
     * the reachability row advertises nothing.
     */
    @Test
    fun `a stale host from an older version migrates back to the default`() {
        context.getSharedPreferences("gateway_config", Context.MODE_PRIVATE)
            .edit()
            .putString("host", "0.0.0.0")
            .commit()
        val config = GatewayConfig(context)
        assertEquals(GatewayConfig.DEFAULT_HOST, config.host)
        assertEquals("", config.reachableFromNetwork())
    }

    /**
     * The defect: a host that is not a loopback spelling stayed in the URL,
     * and the policy then refused the cleartext call - every app-to-gateway
     * read and the WebView's first load failed over a gateway that was up and
     * listening on the port.
     */
    @Test
    fun `a lan host is rewritten to loopback`() {
        assertEquals(
            "http://127.0.0.1:20130/",
            urlFor("192.168.1.5"),
        )
    }

    /**
     * The same rewrite for the IPv6 spellings a device reports, bracketed
     * only ever solved the `URI` parse - which the platform's cleartext
     * refusal never asked about.
     */
    @Test
    fun `an ipv6 literal is rewritten to loopback`() {
        val url = urlFor("fe80::1")
        assertEquals("http://127.0.0.1:20130/", url)
        assertEquals("127.0.0.1", URI(url).host)
    }
}