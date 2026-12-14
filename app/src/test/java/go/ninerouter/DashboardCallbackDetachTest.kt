package go.ninerouter.app

import android.content.Context
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * What the dashboard's WebViewClient does after the view that owned it is gone.
 *
 * The fragment had no `onDestroyView`, so a rotation or a navigation away kept
 * the WebView — and its client — alive while the fragment detached. The next
 * page event then ran `saveLastUrl`'s `requireContext()` on a detached fragment
 * and threw IllegalStateException on the main thread, taking the app down.
 * `DashboardWaiterDetachTest` pins the same outliving-client pattern for the
 * readiness thread.
 *
 * The proof is the client, not a screenshot: the page events are driven at the
 * installed client after the activity is destroyed, which is the moment the
 * crash used to land.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardCallbackDetachTest {

    @Test
    fun `a page event after the view was destroyed does not throw`() {
        // A port nothing listens on: the readiness thread stays in its poll
        // loop, so the dashboard is on screen but never finishes loading —
        // the same setup DashboardWaiterDetachTest uses.
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = closed.localPort
        closed.close()
        val app = ApplicationProvider.getApplicationContext<Context>()
        GatewayConfig(app).host = "127.0.0.1"
        GatewayConfig(app).port = port.toString()
        DashboardFragment.clearLastUrl(app)

        val controller: ActivityController<AppHostActivity> =
            Robolectric.buildActivity(AppHostActivity::class.java).setup()
        controller.get().showDashboard()
        controller.get().supportFragmentManager.executePendingTransactions()
        val fragment = controller.get().supportFragmentManager
            .findFragmentByTag("dashboard") as DashboardFragment
        val webView = fragment.requireView().findViewById<WebView>(R.id.webview)
        val client = webView.webViewClient

        // The rotation, and then the page events that used to crash: the
        // gateway answers after the operator has already navigated away.
        controller.pause().stop().destroy()

        client.onPageStarted(webView, "https://127.0.0.1:$port/keys", null)
        client.onPageFinished(webView, "https://127.0.0.1:$port/usage")

        controller.close()
    }
}