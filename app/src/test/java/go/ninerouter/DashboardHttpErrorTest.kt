package go.ninerouter.app

import android.content.Context
import android.net.Uri
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.widget.ProgressBar
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * What an HTTP error status does to the dashboard chrome.
 *
 * The client overrode `onReceivedError` but not `onReceivedHttpError`, so a
 * gateway answer carrying a 5xx/4xx status was a *success* to the WebView:
 * the gateway's raw error body rendered as the dashboard with the progress
 * bar hidden and the retry view never shown. AGENTS.md §4.7 keeps the
 * dashboard on the gateway's own origin, so the body an operator sees is
 * always the gateway's own error page.
 *
 * The proof is the paint, not the status: the callback is driven at the
 * installed client the way a 502 from the gateway would, and the error view
 * and the progress bar are read back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardHttpErrorTest {

    private lateinit var controller: ActivityController<AppHostActivity>

    @Before
    fun openDashboard() {
        // A port nothing listens on keeps the readiness waiter in its poll
        // loop, so the dashboard is on screen but never answers — the state
        // a gateway mid-error is in when the callback lands.
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = closed.localPort
        closed.close()
        val app = ApplicationProvider.getApplicationContext<Context>()
        GatewayConfig(app).host = "127.0.0.1"
        GatewayConfig(app).port = port.toString()
        DashboardFragment.clearLastUrl(app)

        controller = Robolectric.buildActivity(AppHostActivity::class.java).setup()
        controller.get().showDashboard()
        controller.get().supportFragmentManager.executePendingTransactions()
    }

    @After
    fun closeActivity() {
        Thread.getAllStackTraces().keys
            .filter { it.name == "dashboard-waiter" }
            .forEach { it.interrupt() }
        controller.close()
    }

    @Test
    fun `an HTTP error status on the main frame paints the error view`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val fragment = controller.get().supportFragmentManager
            .findFragmentByTag("dashboard") as DashboardFragment
        val webView = fragment.requireView().findViewById<WebView>(R.id.webview)
        val progress = fragment.requireView().findViewById<ProgressBar>(R.id.progress)
        val errorView = fragment.requireView().findViewById<View>(R.id.error_view)

        // 502: a success to the WebViewClient without
        // onReceivedHttpError, which is the whole defect.
        webView.webViewClient.onReceivedHttpError(
            webView,
            mainFrameRequest(GatewayConfig(app).dashboardUrl()),
            null,
        )

        assertEquals(
            "an HTTP error body rendered as a dashboard page",
            View.VISIBLE,
            errorView.visibility,
        )
        assertEquals(
            "the progress bar kept spinning over the gateway's error body",
            View.GONE,
            progress.visibility,
        )
    }

    private fun mainFrameRequest(url: String): WebResourceRequest =
        object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)
            override fun isForMainFrame(): Boolean = true
            override fun isRedirect(): Boolean = false
            override fun hasGesture(): Boolean = false
            override fun getMethod(): String = "GET"
            override fun getRequestHeaders(): Map<String, String> = emptyMap()
        }
}