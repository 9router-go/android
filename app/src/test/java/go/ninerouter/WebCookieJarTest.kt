package go.ninerouter.app

import okhttp3.Cookie
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A fixed epoch millis, so no test here touches a clock. */
private const val NOW = 1_700_000_000_000L

/**
 * How [WebCookieJar.renderCookie] turns an OkHttp cookie into the string
 * `CookieManager.setCookie` accepts, and how [WebCookieJar.rebuild] turns the
 * string the store hands back into those cookies again.
 *
 * The scope a server set is part of that round trip: the store returns each
 * cookie with the attributes it was written with, so reading the `Path` back
 * is what keeps a `/dashboard`-scoped session off every other path on the
 * host. The read side is tested as its own function — renderCookie takes the
 * clock as an argument and rebuild takes the store's string — because those
 * are the parts worth testing, while the store read and write stay with the
 * device-side caller.
 *
 * OkHttp's [Cookie.expiresAt] is an absolute epoch time in **millis**; the
 * WebView store reads Max-Age as seconds **from now**. Rendering
 * `expiresAt / 1000` handed the store a value near 1.7 billion, which it read
 * as ~54 years, so a cookie the gateway had expired stayed in the WebView
 * store and the dashboard kept serving a dead session. `renderCookie` takes
 * the clock as an argument because the decision — remaining seconds, or none
 * for a session cookie — is the part worth testing, while the store write and
 * the clock read stay with the device-side caller.
 */
class WebCookieJarTest {

    private fun cookie(build: Cookie.Builder.() -> Unit): Cookie =
        Cookie.Builder()
            .name("dashboard_session")
            .value("s3cret")
            .domain("localhost")
            .path("/")
            .apply(build)
            .build()

    private fun maxAgeOf(rendered: String): String? =
        rendered.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("Max-Age=") }
            ?.removePrefix("Max-Age=")

    @Test
    fun `a persistent cookie renders Max-Age as its remaining seconds`() {
        // One hour out is 3600 seconds, not the epoch the raw value carried.
        val rendered = WebCookieJar.renderCookie(
            cookie { expiresAt(NOW + 60L * 60 * 1000) },
            NOW,
        )

        assertEquals("3600", maxAgeOf(rendered))
    }

    @Test
    fun `a cookie that has already expired renders Max-Age 0`() {
        // Max-Age 0 is the store's delete: the server says the cookie is gone,
        // so the WebView must not keep it either.
        assertEquals(
            "0",
            maxAgeOf(WebCookieJar.renderCookie(cookie { expiresAt(NOW - 60_000) }, NOW)),
        )
    }

    @Test
    fun `an already-deleted cookie renders Max-Age 0 rather than nothing`() {
        // expiresAt(0) is the "delete me" OkHttp itself normalises to
        // Long.MIN_VALUE; rendering nothing would leave a live cookie behind.
        assertEquals(
            "0",
            maxAgeOf(WebCookieJar.renderCookie(cookie { expiresAt(0L) }, NOW)),
        )
    }

    @Test
    fun `a far-future expiry renders seconds the store can act on`() {
        val rendered = WebCookieJar.renderCookie(cookie { expiresAt(Long.MAX_VALUE) }, NOW)
        val maxAge = requireNotNull(maxAgeOf(rendered)).toLong()

        // Sanity bound: 1e12 seconds is past year 33658, while the bug this
        // replaces emitted the raw epoch — ~1.7e12 for a cookie set now.
        assertTrue("expected a positive lifetime, got $maxAge", maxAge > 0)
        assertTrue("expected a sane lifetime, got $maxAge", maxAge < 1e12.toLong())
    }

    @Test
    fun `a fractional second of life left renders Max-Age 0 not a negative`() {
        // (expiresAt - now) / 1000 truncates, so sub-second life reads as 0 —
        // the clamp exists so it can never read as a value below zero.
        assertEquals(
            "0",
            maxAgeOf(WebCookieJar.renderCookie(cookie { expiresAt(NOW + 500) }, NOW)),
        )
    }

    @Test
    fun `a session cookie carries no Max-Age at all`() {
        // A session cookie must die with the session. Emitting any Max-Age is
        // what pinned the dashboard cookie to the store permanently, so the
        // attribute is omitted, not zeroed.
        val rendered = WebCookieJar.renderCookie(cookie { }, NOW)

        assertFalse("session cookie must not carry Max-Age: $rendered", rendered.contains("Max-Age"))
        assertEquals(
            "dashboard_session=s3cret; Path=/; Domain=localhost",
            rendered,
        )
    }

    @Test
    fun `scope and flag attributes still render exactly as the server sent them`() {
        // The contract around Max-Age did not change: only path/domain the
        // server sent are carried, in the same order, with the same flags.
        val rendered = WebCookieJar.renderCookie(
            cookie {
                path("/dashboard")
                expiresAt(NOW + 24L * 60 * 60 * 1000)
                secure()
                httpOnly()
            },
            NOW,
        )

        assertEquals(
            "dashboard_session=s3cret; Path=/dashboard; Domain=localhost; Max-Age=86400; Secure; HttpOnly",
            rendered,
        )
    }

    @Test
    fun `a cookie survives the store round trip with the scope the server set`() {
        // The WebView store hands the rendered cookie back, Path included.
        // Reading it back is what keeps a /dashboard-scoped session off every
        // other path on the host; skipping the rest of the attribute pairs is
        // what keeps them from being rebuilt as cookies of their own.
        val raw = WebCookieJar.renderCookie(
            cookie {
                path("/dashboard")
                expiresAt(NOW + 24L * 60 * 60 * 1000)
                secure()
                httpOnly()
            },
            NOW,
        )

        val loaded = WebCookieJar.rebuild(raw, "localhost")

        assertEquals("attribute pairs must not become cookies: $raw", 1, loaded.size)
        val reloaded = loaded.single()
        assertEquals("dashboard_session", reloaded.name)
        assertEquals("s3cret", reloaded.value)
        assertEquals("/dashboard", reloaded.path)
    }
}