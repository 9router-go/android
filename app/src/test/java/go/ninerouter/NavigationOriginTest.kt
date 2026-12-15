package go.ninerouter.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The origin check for navigations the WebView starts itself - a link, an
 * SSO/consent redirect, in-page routing - as opposed to what the operator
 * types, which is [navigableTarget]'s job.
 *
 * The two rules differ on purpose. A typed loopback address loads on any
 * port, because a developer runs the gateway where they choose. A navigation
 * the page starts carries no operator intent and the app's chrome still
 * presents whatever renders as the dashboard, so the only origin allowed is
 * the exact one the dashboard was opened on: a second loopback address is a
 * different listener on the device, not this gateway.
 *
 * [allowsNavigation] is the pure decision; the fragment owns the load and the
 * prefs, because those need a device.
 */
class NavigationOriginTest {

    private val dashboardUrl = "http://127.0.0.1:20130/"

    @Test
    fun `the dashboard origin keeps a navigation inside the dashboard`() {
        assertTrue(allowsNavigation("http://127.0.0.1:20130/settings", dashboardUrl))
        assertTrue(allowsNavigation("http://127.0.0.1:20130/agents?tab=1", dashboardUrl))
    }

    @Test
    fun `a foreign host is refused`() {
        // The gateway really redirects its dashboard pages to external IdPs,
        // so this case is on the device path, not theoretical.
        assertFalse(allowsNavigation("http://evil.example", dashboardUrl))
        assertFalse(allowsNavigation("https://www.example.com/login", dashboardUrl))
    }

    @Test
    fun `a second loopback address is refused`() {
        // A different port on loopback is a different listener on the device,
        // not this gateway: it is what the typed rule allows and a navigation
        // must not.
        assertFalse(allowsNavigation("http://localhost:9999/", dashboardUrl))
        assertFalse(allowsNavigation("http://127.0.0.1:8080/", dashboardUrl))
    }

    @Test
    fun `userinfo on a good host is refused`() {
        assertFalse(allowsNavigation("http://user@127.0.0.1:20130/", dashboardUrl))
    }

    @Test
    fun `a scheme that is not http is refused`() {
        assertFalse(allowsNavigation("javascript:alert(1)", dashboardUrl))
        assertFalse(allowsNavigation("file:///etc/passwd", dashboardUrl))
    }
}