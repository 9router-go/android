package go.ninerouter.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment

/**
 * The full-screen dashboard: one WebView pointed at the gateway's Svelte
 * bundle, with a browser bar at the bottom (back / forward / URL / App).
 *
 * The dashboard is the same Svelte bundle the desktop binary serves, so it
 * inherits every feature without a matching change here.
 *
 * Navigation model:
 * - Back / Forward walk the WebView's own history (the dashboard uses
 *   pushState, so each page push is a history entry).
 * - The URL field is two-way: it shows the current URL and accepts a
 *   typed URL (Enter navigates).
 * - The App button calls [onExitListener] to return to the native app.
 * - The last URL is remembered in a companion object, so reopening the
 *   dashboard restores the previous page rather than the home view.
 */
class DashboardFragment : Fragment() {

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var errorView: View
    private lateinit var errorText: TextView
    private lateinit var retryButton: Button
    private lateinit var dashBack: ImageView
    private lateinit var dashForward: ImageView
    private lateinit var dashUrl: EditText
    private lateinit var dashAppBtn: TextView

    var onExitListener: (() -> Unit)? = null

    /**
     * The one readiness waiter that may be polling.
     *
     * A single-flight guard, not a counter: a retry tap replaces this
     * reference and interrupts the thread behind it, and onDestroyView
     * interrupts and clears it, so no waiter outlives the view it was
     * started for.
     */
    private var waiter: Thread? = null

    private val dashboardUrl: String
        get() = GatewayConfig(requireContext()).dashboardUrl()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.fragment_dashboard, container, false)
        webView = view.findViewById(R.id.webview)
        progress = view.findViewById(R.id.progress)
        errorView = view.findViewById(R.id.error_view)
        errorText = view.findViewById(R.id.error_text)
        retryButton = view.findViewById(R.id.retry_button)
        dashBack = view.findViewById(R.id.dash_back)
        dashForward = view.findViewById(R.id.dash_forward)
        dashUrl = view.findViewById(R.id.dash_url_input)
        dashAppBtn = view.findViewById(R.id.dash_app_btn)

        setupWebView(view)
        setupBrowserBar(view)

        GatewayService.start(requireContext())
        loadDashboardWhenReady()
        return view
    }

    // ── WebView ─────────────────────────────────────────────────────────

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(view: View) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = dashboardMixedContentMode(dashboardUrl)
            cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        }
        webView.clearCache(true)
        webView.clearHistory()
        webView.clearFormData()
        if (BuildConfig.DEBUG && android.provider.Settings.Global.getInt(
                requireContext().contentResolver,
                android.provider.Settings.Global.ADB_ENABLED,
                0,
            ) == 1
        ) {
            android.webkit.WebView.setWebContentsDebuggingEnabled(true)
        }
        webView.webViewClient = object : WebViewClient() {
            // The gateway origin the dashboard was set up with, captured once:
            // dashboardUrl reads the context, and this client outlives the view
            // it was installed on, so a navigation callback must not need one.
            val gatewayUrl = dashboardUrl

            // The client outlives the view it was installed on: once the
            // fragment is detached the fragment context is gone and the
            // save-url write in onPageFinished throws. A pause still saves
            // first, so no page is lost by turning these away.
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (!isAdded || getView() == null) return
                progress.visibility = View.VISIBLE
                errorView.visibility = View.GONE
            }

            // AGENTS.md §4.7 from the page side: the bar checks what the
            // operator types, but a link, an SSO/consent redirect or any
            // in-page navigation navigates the WebView with no bar involved,
            // and the app's chrome still presents it as the dashboard. The
            // gateway really does redirect its dashboard pages to external
            // IdPs, so a dashboard page can carry a foreign origin inside it.
            // A navigation that is not the gateway's own origin is refused and
            // the WebView stays where it was: the foreign page never renders,
            // and onPageFinished never persists its address as lastUrl.
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url == null) return false
                if (allowsNavigation(url, gatewayUrl)) return false
                AppLog.w(TAG, "blocked a navigation off the gateway origin: $url")
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!isAdded || getView() == null) return
                progress.visibility = View.GONE
                url?.let {
                    dashUrl.setText(it)
                    dashUrl.setSelection(it.length)
                    saveLastUrl(it)
                }
                syncNavButtons()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (!isAdded || getView() == null) return
                if (request?.isForMainFrame != true) return
                showGatewayError()
            }

            // A status-bearing answer (500/502/404) lands here, not in
            // onReceivedError: to the WebView the load succeeded. Without
            // this override the gateway's own error body rendered as the
            // dashboard with the retry view hidden.
            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                if (!isAdded || getView() == null) return
                if (request?.isForMainFrame != true) return
                showGatewayError(errorResponse?.statusCode ?: 0)
            }
        }
        retryButton.setOnClickListener {
            GatewayService.start(requireContext())
            errorView.visibility = View.GONE
            progress.visibility = View.VISIBLE
            loadDashboardWhenReady()
        }
    }

    /**
     * The one error paint the load failures share.
     *
     * A main-frame load failure and an HTTP error status are the same thing
     * to the operator: the gateway is not serving the dashboard, so the
     * progress bar stops, the error view comes back and the retry button
     * offers the one recovery there is.
     */
    private fun showGatewayError(statusCode: Int = 0) {
        progress.visibility = View.GONE
        errorView.visibility = View.VISIBLE
        errorText.text = buildString {
            append(getString(R.string.gateway_failed))
            append("\n\n")
            // A gateway that answered is not a gateway that did not answer:
            // a booted process with a failed dependency answers 500, and the
            // code it gave is the one fact separating that from a closed port.
            if (statusCode > 0) {
                append("The gateway answered on $dashboardUrl with status $statusCode.")
            } else {
                append("The gateway did not answer on $dashboardUrl.")
            }
            append(" Tap retry to restart it.")
        }
    }

    // ── Browser bar ─────────────────────────────────────────────────────

    private fun setupBrowserBar(view: View) {
        dashBack.setOnClickListener {
            if (webView.canGoBack()) webView.goBack()
        }
        dashForward.setOnClickListener {
            if (webView.canGoForward()) webView.goForward()
        }
        dashUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                navigateFromInput()
                true
            } else {
                // An action that is not GO belongs to whoever sent it - the
                // IME's own handler or an accessibility action. Consumed here,
                // it reaches neither and the operator gets no feedback.
                false
            }
        }
        dashAppBtn.setOnClickListener { onExitListener?.invoke() }
    }

    private fun navigateFromInput() {
        val input = dashUrl.text.toString().trim()
        // AGENTS.md §4.7: the dashboard is served by the gateway, so the bar
        // loads nothing else. A rejection leaves the last good URL in place
        // and shows the error view - the rejected address is never typed into
        // a load call and never persisted.
        val target = navigableTarget(input, dashboardUrl) ?: run {
            dashUrl.setText(webView.url ?: lastUrl ?: dashboardUrl)
            dashUrl.setSelection(dashUrl.text.length)
            dashUrl.clearFocus()
            hideKeyboard()
            errorView.visibility = View.VISIBLE
            errorText.text = getString(R.string.dash_url_blocked)
            return
        }
        dashUrl.clearFocus()
        hideKeyboard()
        webView.loadUrl(target)
    }

    private fun syncNavButtons() {
        val alpha = if (webView.canGoBack()) 1f else 0.3f
        dashBack.alpha = alpha
        dashBack.isEnabled = webView.canGoBack()
        val alphaF = if (webView.canGoForward()) 1f else 0.3f
        dashForward.alpha = alphaF
        dashForward.isEnabled = webView.canGoForward()
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
            as? InputMethodManager
        imm?.hideSoftInputFromWindow(dashUrl.windowToken, 0)
    }

    // ── Loading ─────────────────────────────────────────────────────────

    private fun loadDashboardWhenReady() {
        progress.visibility = View.VISIBLE
        errorView.visibility = View.GONE
        // The remembered address survives only for the origin it was read
        // from: a port change in Settings restarts the gateway on a new
        // listener, and the old address would load the dead port for the
        // life of the process - the error view, and a Retry that re-reads
        // the same stale URL every tap.
        val target = rememberedTarget(lastUrl, dashboardUrl)
        // The waiter outlives the view it was started for: rotating or
        // navigating away mid-wait detaches the fragment, and requireContext()
        // from this thread then threw IllegalStateException on a daemon thread
        // with no handler, taking the process down (AGENTS.md 4.4). The launch
        // facts are read off the application context once, here on the main
        // thread, so neither the poll nor the sign-in needs a fragment context.
        val app = requireContext().applicationContext
        // One waiter: a retry tap starts a new one, so the predecessor is
        // cancelled first. Three taps used to leave three waiters polling and
        // every one of them loadUrl'ing a WebView that was already gone.
        waiter?.interrupt()
        lateinit var threadRef: Thread
        threadRef = Thread {
            val status = waitForListener(app)
            if (status == 200) signInIfNeeded(app)
            view?.post {
                if (waiter !== threadRef) return@post
                if (status == 200) {
                    progress.visibility = View.GONE
                    webView.loadUrl(target)
                } else {
                    showGatewayError(status)
                }
            }
        }
        threadRef.name = "dashboard-waiter"
        threadRef.isDaemon = true
        waiter = threadRef
        threadRef.start()
    }

    /**
     * Waits for the gateway's answer, polling the shared readiness probe.
     *
     * The readiness rule itself lives in [GatewayProbe.statusBlocking]; this
     * loop owns only the budget. It used to carry a second copy of the probe
     * inline, and the two drifted: a fix to one left the dashboard — the screen
     * operators look at — running the stale one.
     *
     * The answer is the status code the gateway gave: 200 when the load may
     * proceed, the code it answered with when it answered broken (a booted
     * process with a failed dependency answers 500, and waiting the budget
     * out cannot fix that), and 0 when it never answered at all. Collapsing
     * the answered-with-error case into the same verdict as a closed port is
     * what used to tell the operator "did not answer" about a gateway that
     * answered every poll.
     */
    private fun waitForListener(app: Context, timeoutMs: Long = 20_000): Int {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            // An answered gateway is up, even when its answer is an error:
            // only no answer keeps polling.
            val status = GatewayProbe.statusBlocking(app)
            if (status != null) return status
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return 0
            }
            // A completed pass, and a pass is what re-reads the fragment:
            // counting them is how a test waits on the crash instead of
            // sleeping past an interval and hoping to catch one.
            waiterPollPasses++
        }
        return 0
    }

    private fun signInIfNeeded(app: Context) {
        val store = DashboardPasswordStore(app)
        if (!store.hasCredential()) return
        val client = DashboardAuthClient(app)
        when (val result = kotlinx.coroutines.runBlocking { client.login(store.password) }) {
            is DashboardAuthClient.LoginResult.Done -> Unit
            is DashboardAuthClient.LoginResult.Rejected -> {
                AppLog.w(TAG, "auto-login rejected, dropping the stored password")
                store.clear()
            }
            // A refusal is not a wrong password. SSO-only and
            // transport-closed gates, a login lockout and a gateway that
            // could not be reached are all fixed by something other than
            // retyping the credential, so it stays stored — and the reason
            // reaches the operator, who otherwise watched the gateway's own
            // login form load with no line saying the app had already tried.
            is DashboardAuthClient.LoginResult.Forbidden ->
                noticeAutoLogin(app, result.message)
            is DashboardAuthClient.LoginResult.Unreachable ->
                noticeAutoLogin(app, result.reason)
        }
    }

    /**
     * Tells the operator why the automatic sign-in did not happen.
     *
     * This runs on the dashboard's waiter thread, and a [Toast] needs a
     * looper, so the paint is handed to the main thread rather than being
     * attempted here. The context is the application context the waiter
     * already carries: the fragment view may be gone by the time the gateway
     * answers, and the operator still needs to know.
     */
    private fun noticeAutoLogin(app: Context, reason: String) {
        AppLog.w(TAG, "auto-login did not sign in: $reason")
        android.os.Handler(Looper.getMainLooper()).post {
            Toast.makeText(app, reason, Toast.LENGTH_LONG).show()
        }
    }

    // ── Navigation ──────────────────────────────────────────────────────

    fun goBack(): Boolean {
        if (webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return false
    }

    override fun onPause() {
        super.onPause()
        // The save-url write stays ahead of the detach guard below: a pause
        // happens while the fragment is still added, and dropping it there
        // would lose the page the operator was last on.
        webView.url?.let { saveLastUrl(it) }
    }

    /**
     * Tears the WebView down with the view that owns it.
     *
     * Without this the WebView kept a discarded view tree across a rotation
     * (the leak), and the WebViewClient stayed live: `onPageFinished`,
     * `onReceivedError` and `onPause` then reached `requireContext()` on a
     * detached fragment and threw IllegalStateException on the main thread.
     * The client is detached first so no callback can fire at the half-torn
     * WebView, and [saveLastUrl]'s write has already happened in [onPause].
     */
    override fun onDestroyView() {
        // The waiter polls for 20 s against a gateway that may never come;
        // without the interrupt its next pass re-reads this fragment and its
        // post loadUrl's the WebView this method is about to destroy.
        waiter?.interrupt()
        waiter = null
        webView.webViewClient = object : WebViewClient() {}
        webView.stopLoading()
        webView.removeAllViews()
        webView.destroy()
        super.onDestroyView()
    }

    private fun saveLastUrl(url: String) {
        lastUrl = url
        requireContext()
            .getSharedPreferences("dashboard", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_URL, url)
            .apply()
    }

    companion object {
        const val TAG = "DashboardFragment"
        private const val KEY_LAST_URL = "last_url"
        var lastUrl: String? = null
            private set

        /**
         * How many poll passes the waiter has completed.
         *
         * [waitForListener] re-reads the fragment once per pass, so a pass that
         * completes after the fragment went away is one exposure the detach has
         * already had - the observable a detach test can wait on instead of
         * sleeping past a poll interval and hoping one lands inside it.
         *
         * Pure loop state, deliberately: reading `isAdded` or `view` from this
         * thread takes the shadow lock the main thread holds through a
         * lifecycle transition, which stalls that transition rather than
         * observing it.
         */
        @Volatile
        internal var waiterPollPasses: Int = 0

        fun clearLastUrl(context: android.content.Context) {
            lastUrl = null
            context.getSharedPreferences("dashboard", android.content.Context.MODE_PRIVATE)
                .edit().remove(KEY_LAST_URL).apply()
        }
    }
}

/** Hosts that are always the operator's own machine, whatever the port. */
private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1")

/** `scheme:` at the start, or nothing at all for a bare path. */
private val SCHEME_PREFIX = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")

/**
 * Whether a WebView-initiated navigation to [url] may stay in the dashboard.
 *
 * [navigableTarget] decides what the address bar may load, and it is looser
 * than this on purpose: a developer runs the gateway on a loopback port of
 * their own choosing, so a *typed* loopback address loads. A navigation the
 * page starts is not the operator typing - it is a link, an SSO/consent
 * redirect, or in-page routing - and the app's chrome still presents whatever
 * renders as the dashboard. The origin it must keep to is therefore the one
 * exact origin the dashboard was opened on: the host and port of
 * [dashboardUrl], http or https, no `user@`. A second loopback address is a
 * different listener on the device, not this gateway, and is refused like any
 * other foreign host.
 *
 * This is the decision half only: the fragment still owns the load and the
 * prefs, because those need a device. The pure function is what lets a JVM
 * test pin the refused cases.
 */
internal fun allowsNavigation(url: String, dashboardUrl: String): Boolean {
    val target = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
    if (target.userInfo != null) return false
    val scheme = target.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return false
    val host = target.host?.lowercase() ?: return false
    val base = runCatching { java.net.URI(dashboardUrl) }.getOrNull() ?: return false
    return host == base.host?.lowercase() && target.port == base.port
}

/**
 * The address a dashboard open may reuse from the app's memory, or
 * [baseUrl] when the memory does not fit this gateway.
 *
 * SettingsFragment writes a new port and restarts the gateway on it, while
 * [DashboardFragment]'s remembered address still carries the old one: the
 * next open would load it, paint the error view, and hand Retry the same
 * dead URL for the life of the process. The memory survives only for the
 * origin it was read from, which is the rule [allowsNavigation] already
 * spells for navigations the page starts - the remembered address loads
 * when it is on the current origin, and the base loads otherwise.
 */
internal fun rememberedTarget(lastUrl: String?, baseUrl: String): String =
    if (lastUrl != null && allowsNavigation(lastUrl, baseUrl)) lastUrl else baseUrl

/**
 * The one URL [DashboardFragment.navigateFromInput] may load for what the
 * operator typed, or null when it is not the gateway.
 *
 * AGENTS.md §4.7 is the rule this enforces: the dashboard is served by the
 * gateway, so the bar that carries the app's chrome may open the gateway and
 * nothing else. A typed remote host loads inside chrome that looks like the
 * dashboard - the operator cannot tell the two apart - which makes it a
 * credential-phishing surface rather than a cosmetic one.
 *
 * Two things are allowed: loopback (127.0.0.1, localhost, ::1) on any port,
 * because a developer runs the gateway somewhere of their own choosing, and
 * the configured gateway origin derived from [baseUrl], because the operator
 * may bind the gateway to a LAN address on purpose. Everything else - a
 * remote host, a lookalike such as 127.0.0.1.evil.com, a scheme that is not
 * http/https, an address carrying `user@`, an empty or unparsable string -
 * returns null, and the caller shows the error view rather than loading it.
 *
 * A string with no scheme is a path, not a URL: it is resolved against the
 * gateway origin and stays inside the dashboard, which is how the Svelte
 * bundle's own pushState addresses are typed by hand.
 *
 * This is the decision half only: the fragment still owns the load and the
 * prefs, because those need a device. The pure function is what lets a JVM
 * test pin the rejected cases.
 */
internal fun navigableTarget(input: String, baseUrl: String): String? {
    val typed = input.trim()
    if (typed.isEmpty()) return null
    val scheme = SCHEME_PREFIX.find(typed)?.groupValues?.get(1)?.lowercase()
    if (scheme == null) return baseUrl + typed
    if (scheme != "http" && scheme != "https") return null
    val uri = runCatching { java.net.URI(typed) }.getOrNull() ?: return null
    // `user@host` puts a trusted-looking host beside a foreign one. The
    // gateway origin has no user, so an address that carries one is never
    // the dashboard, whatever follows the `@`.
    if (uri.userInfo != null) return null
    val host = uri.host?.trim('[', ']')?.lowercase() ?: return null
    if (host in LOOPBACK_HOSTS) return typed
    val base = runCatching { java.net.URI(baseUrl) }.getOrNull() ?: return null
    val baseHost = base.host?.trim('[', ']')?.lowercase() ?: return null
    if (host == baseHost && uri.port == base.port) return typed
    return null
}

/**
 * The WebView's mixed-content mode for a dashboard at [baseUrl].
 *
 * MIXED_CONTENT_ALWAYS_ALLOW let any https page the operator typed into the
 * address bar pull http subresources: the page looks like the gateway and is
 * not. NEVER_ALLOW costs the real dashboard nothing — it is
 * `http://127.0.0.1:<port>`, its assets are same-origin http, and a page that
 * is entirely http has no mixed content to block — and it makes the typed
 * https origin untrustworthy to impersonate. The parameter stays so the rule
 * reads against the URL it governs; there is no origin for which the answer
 * changes, and a future exception has to argue with this doc.
 *
 * This is the page's half of the loopback scoping §4.7 requires; the other
 * half is `network_security_config`, where the base-config entry used to
 * permit cleartext for every host.
 */
internal fun dashboardMixedContentMode(baseUrl: String): Int =
    android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
