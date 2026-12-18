package go.ninerouter.app

import android.webkit.CookieManager
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.CookieJar
import okhttp3.HttpUrl

/**
 * The one cookie store both HTTP clients and the WebView share.
 *
 * OkHttp's default jar keeps cookies in memory, which is fine for a client
 * that never hands them to anything else. It is not fine here: the app signs
 * in over HTTP ([DashboardAuthClient.login]) and then loads the dashboard in
 * a WebView, and a session the WebView cannot see is a login form on a page
 * the operator has already unlocked.
 *
 * [android.webkit.CookieManager] is the WebView's own store, so writing the
 * login cookie through it and reading it back on the next HTTP call keeps the
 * two in step without a second session.
 */
class WebCookieJar : okhttp3.CookieJar {

    private val web: CookieManager = CookieManager.getInstance()

    override fun saveFromResponse(url: HttpUrl, cookies: List<okhttp3.Cookie>) {
        // One now per response: the cookies in it were issued together, so a
        // per-cookie clock read could give the same expiry two lifetimes.
        val now = System.currentTimeMillis()
        for (cookie in cookies) {
            // setCookie takes a value, not a Cookie, so the attributes have to
            // be rendered by hand. Only the path/domain the server sent are
            // carried, because a bridge that invents its own scope writes a
            // cookie the gateway would not have.
            web.setCookie(url.toString(), renderCookie(cookie, now))
        }
        web.flush()
    }

    override fun loadForRequest(url: HttpUrl): List<okhttp3.Cookie> {
        val raw = web.getCookie(url.toString()) ?: return emptyList()
        return rebuild(raw, url.host)
    }

    /**
     * Accepts cookies in the WebView's store. Safe with no WebView in the
     * process: `setAcceptCookie` is global, and the third-party variant takes
     * a null WebView to mean "no per-view override" rather than to dereference
     * it — but it is the one call that must not be the first thing a startup
     * path runs, because an old WebView build throws rather than ignoring a
     * null there. Failing quietly is the correct trade: a cookie the WebView
     * would not accept is still a cookie the HTTP client can send.
     */
    fun enable() {
        web.setAcceptCookie(true)
        runCatching { web.setAcceptThirdPartyCookies(null, true) }
        web.flush()
    }

    /**
     * Drops every cookie this jar holds, for good.
     *
     * Every password write the gateway takes — a rotation through
     * [DashboardAuthClient.changePassword] or a reset through
     * [DashboardApi.resetPassword] — revokes the sessions it had issued, so
     * the cookie this jar still carries is dead server-side the moment the
     * gateway answers. Leaving it in the store is what kept it on the wire:
     * both HTTP clients and the WebView re-sent a revoked session until the
     * app process died.
     *
     * `removeAllCookie`, not `removeSessionCookie`: the store is not this
     * jar's alone — it is the WebView's process-wide store, and a persistent
     * cookie left by a gateway that sets one is just as revoked. This jar is
     * the app's only cookie store, so clearing all of it clears this jar.
     */
    fun clear() {
        web.removeAllCookie()
        web.flush()
    }

    companion object {

        /**
         * The value-bearing attributes a rendered cookie carries, so a pair
         * named for one is never rebuilt as a cookie of its own.
         */
        private val ATTRIBUTE_NAMES = setOf("path", "domain", "max-age", "expires", "samesite")

        /**
         * Rebuilds the cookies [raw] — the `name=value; Attr=…` string
         * [CookieManager.getCookie] hands back — against [host], the host of
         * the URL they were read for.
         *
         * The store returns each cookie with the attributes it was written
         * with, and an attribute pair names its own attribute, so the pairs
         * after a cookie's `name=value` describe that cookie: reading `Path`
         * back is what keeps the scope the server set, and skipping the rest
         * is what stops them being rebuilt as cookies of their own. A
         * `Cookie.Builder` that cannot name a domain is a cookie that would
         * not be sent back, so pairs that fail to build are dropped.
         */
        internal fun rebuild(raw: String, host: String): List<okhttp3.Cookie> {
            val loaded = mutableListOf<okhttp3.Cookie>()
            var building: okhttp3.Cookie.Builder? = null
            fun flush() {
                building?.let { builder ->
                    runCatching { builder.build() }.getOrNull()?.let { cookie -> loaded.add(cookie) }
                }
                building = null
            }
            for (piece in raw.split(';')) {
                val parts = piece.trim().split('=', limit = 2)
                if (parts.size != 2) continue
                val (name, value) = parts
                val pending = building
                if (pending != null && name.lowercase() in ATTRIBUTE_NAMES) {
                    // OkHttp requires a leading slash, so a store that emits a
                    // bare Path= leaves the builder on its default.
                    if (name.lowercase() == "path" && value.startsWith("/")) pending.path(value)
                    continue
                }
                flush()
                building = okhttp3.Cookie.Builder()
                    .name(name)
                    .value(value)
                    .domain(host)
            }
            flush()
            return loaded
        }

        /**
         * Renders one cookie as the `name=value; Attr=…` string
         * [CookieManager.setCookie] accepts, with [now] the epoch millis
         * Max-Age is measured from.
         *
         * OkHttp's [Cookie.expiresAt] is an absolute epoch time in millis,
         * while the WebView store reads Max-Age as seconds *from now*.
         * Rendering `expiresAt / 1000` therefore hands the store a number
         * near 1.7 billion, which the store reads as ~54 years: every cookie
         * this jar writes — the login session included — survives in the
         * WebView store long after the gateway deleted its session. So a
         * persistent cookie is rendered as its remaining lifetime, clamped at
         * zero once it has passed, and a session cookie carries no Max-Age at
         * all, because emitting one is what pinned these forever.
         */
        internal fun renderCookie(cookie: Cookie, now: Long): String = buildString {
            append(cookie.name).append('=').append(cookie.value)
            if (cookie.path.isNotEmpty()) append("; Path=").append(cookie.path)
            if (cookie.domain.isNotEmpty()) append("; Domain=").append(cookie.domain)
            if (cookie.persistent) {
                // Compare before subtracting: an expiry OkHttp normalised to
                // Long.MIN_VALUE (a "delete me" cookie) would wrap the
                // subtraction positive and read as a far-future Max-Age.
                val remaining = if (cookie.expiresAt <= now) 0L else (cookie.expiresAt - now) / 1000
                append("; Max-Age=").append(remaining)
            }
            if (cookie.secure) append("; Secure")
            if (cookie.httpOnly) append("; HttpOnly")
        }

        /**
         * The process-wide jar. Both clients must share one instance or a
         * cookie saved by the login client is invisible to the API client.
         */
        val shared: WebCookieJar by lazy { WebCookieJar().apply { enable() } }
    }
}
