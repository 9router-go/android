package go.ninerouter.app

import android.content.Context
import androidx.appcompat.view.ContextThemeWrapper
import androidx.fragment.app.FragmentActivity
import com.google.android.material.textfield.TextInputEditText
import go.ninerouter.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * Which verbs the Tailscale card keeps beside a running node.
 *
 * showTailscaleUrl disables Start on purpose: re-running `tailscale up`
 * tears down and re-creates a node that is already serving, and the
 * operator would read the reconnect as a failure. The finally of
 * [ReachabilitySection.startTailscale] used to re-enable Start
 * unconditionally, so a successful start finished with a live Start button
 * beside a running node — the exact wrong verb, offered. Stop is the
 * action that is actually available there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReachabilityTailscaleButtonTest {

    /**
     * The tunnel client the test drives: every read answers at once, so
     * Main.immediate runs the whole enable inline and the finished state is
     * the one the statements produce.
     */
    private class FakeTunnelApi(context: Context) : TunnelApiClient(context) {
        /** What the check after enable reports. Empty until the test sets it. */
        var nodeUrl = ""

        override suspend fun tailscaleEnable(key: String): TunnelApiClient.Result =
            TunnelApiClient.Result.Ok("ok")

        override suspend fun tailscaleCheck(): TailscaleState =
            TailscaleState(
                installed = true,
                loggedIn = nodeUrl.isNotEmpty(),
                tunnelUrl = nodeUrl,
                reachable = true,
            )
    }

    @Test
    fun `a successful start leaves the Start button disabled beside the running node`() {
        val controller: ActivityController<FragmentActivity> =
            Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val host = controller.get()
        val root = android.view.LayoutInflater.from(
            ContextThemeWrapper(host, R.style.AppTheme),
        ).inflate(R.layout.view_reachability, null)
        val api = FakeTunnelApi(host)
        val section = ReachabilitySection(
            host = host,
            scope = CoroutineScope(Dispatchers.Main.immediate),
            root = root,
            api = api,
        )
        section.attach()
        val startButton = root.findViewById<android.widget.Button>(R.id.button_ts_enable)
        // The card came back with no node running, so Start is the live verb.
        assertTrue("an idle card must offer Start", startButton.isEnabled)
        root.findViewById<TextInputEditText>(R.id.ts_key).setText("tskey-auth")

        // The node comes up: the check the enable path makes reports a URL.
        api.nodeUrl = "https://node.example.ts.net"
        startButton.performClick()

        assertFalse(
            "Start must stay disabled beside a running node: re-running tailscale up tears it down",
            startButton.isEnabled,
        )
        assertEquals(
            "https://node.example.ts.net",
            section.tailscaleUrl,
        )
        controller.pause().stop().destroy()
    }
}