package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The address-bar origin check: what the dashboard bar may load, and what it
 * refuses.
 *
 * This is AGENTS.md §4.6 in testable form. The bar is part of the app's own
 * chrome, so a remote host typed into it renders inside a frame that looks
 * exactly like the dashboard - an operator has no way to tell the two apart,
 * which makes it a credential-phishing surface rather than a cosmetic one.
 * Every case here is decided by [navigableTarget] on a JVM, which is the
 * contract the device-side caller (load + prefs) relies on.
 */
class NavigableTargetTest {

    private val loopbackBase = "http://127.0.0.1:20130/"
    private val lanBase = "http://192.168.1.5:20130/"

    // ── accepted ────────────────────────────────────────────────────────

    @Test
    fun `the gateway address itself loads`() {
        assertEquals(
            "http://127.0.0.1:20130/agents",
            navigableTarget("http://127.0.0.1:20130/agents", loopbackBase),
        )
    }

    @Test
    fun `loopback loads on any port and with any spelling of it`() {
        assertEquals(
            "http://localhost/",
            navigableTarget("http://localhost/", loopbackBase),
        )
        assertEquals(
            "http://localhost:9999/usage",
            navigableTarget("http://localhost:9999/usage", loopbackBase),
        )
        assertEquals(
            "http://[::1]:8080/",
            navigableTarget("http://[::1]:8080/", loopbackBase),
        )
        assertEquals(
            "http://127.0.0.1/",
            navigableTarget("http://127.0.0.1/", loopbackBase),
        )
    }

    @Test
    fun `the host and scheme are the operator's case, not the parser's`() {
        assertEquals(
            "HTTP://127.0.0.1:20130/",
            navigableTarget("HTTP://127.0.0.1:20130/", loopbackBase),
        )
        assertEquals(
            "http://LOCALHOST/foo",
            navigableTarget("http://LOCALHOST/foo", loopbackBase),
        )
    }

    @Test
    fun `the configured gateway origin loads when it is not loopback`() {
        // An operator may bind the gateway to a LAN address on purpose; the
        // dashboard URL then follows that bind, and the bar follows it.
        assertEquals(
            "http://192.168.1.5:20130/agents",
            navigableTarget("http://192.168.1.5:20130/agents", lanBase),
        )
    }

    @Test
    fun `a bare path stays inside the dashboard`() {
        // "settings" is the dashboard's own page, not a URL. It resolves
        // against the gateway origin exactly as it did before the check.
        assertEquals(
            "http://127.0.0.1:20130/settings",
            navigableTarget("settings", loopbackBase),
        )
    }

    // ── refused ─────────────────────────────────────────────────────────

    @Test
    fun `a remote host is refused`() {
        assertNull(navigableTarget("http://www.example.com", loopbackBase))
        assertNull(navigableTarget("https://www.example.com/login", loopbackBase))
        assertNull(navigableTarget("http://evil.example", loopbackBase))
    }

    @Test
    fun `a host that merely starts with the gateway's own is refused`() {
        // 127.0.0.1.evil.com reads as loopback at a glance and is not.
        assertNull(navigableTarget("http://127.0.0.1.evil.com/", loopbackBase))
    }

    @Test
    fun `userinfo on a good host is refused`() {
        // `user@host` shows a trusted host beside a foreign one in the bar.
        assertNull(navigableTarget("http://user@127.0.0.1:20130/", loopbackBase))
        assertNull(navigableTarget("http://user:pass@localhost/", loopbackBase))
    }

    @Test
    fun `the configured host on another port is refused`() {
        // The port is part of the origin: the gateway is only ever the one
        // address GatewayConfig derived from host and port together.
        assertNull(navigableTarget("http://192.168.1.5:9999/", lanBase))
    }

    @Test
    fun `a scheme that is not http is refused`() {
        assertNull(navigableTarget("file:///etc/passwd", loopbackBase))
        assertNull(navigableTarget("javascript:alert(1)", loopbackBase))
        assertNull(navigableTarget("ftp://127.0.0.1/", loopbackBase))
    }

    @Test
    fun `nothing typed, or nothing but space, is refused`() {
        assertNull(navigableTarget("", loopbackBase))
        assertNull(navigableTarget("   ", loopbackBase))
        assertNull(navigableTarget("http://", loopbackBase))
    }
}