package go.ninerouter.app

import android.content.Context
import androidx.appcompat.view.ContextThemeWrapper
import androidx.fragment.app.FragmentActivity
import go.ninerouter.app.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * Which request owns the connector's state line while a start is running.
 *
 * The auto-start paints "Starting…" before it calls enable, and the label is
 * a promise about that request. A status read that landed mid-enable - the
 * second `refresh()` a screen rotate or a return from recents produces -
 * repainted the line from the gateway's answer instead: nothing was running
 * yet, so the card read "Off" over a start that was still in flight, then
 * flipped to "Running" when it landed. Nothing had changed in between, which
 * is the one state this section must never report falsely.
 *
 * The rule is already on the same path for the Tailscale card
 * (`if (!busy) renderTailscaleSupport()` in [ReachabilitySection.refresh]):
 * while a request runs, a refresh reads but does not repaint. This pins the
 * Cloudflare card to the same rule.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReachabilityStartLabelTest {

    /**
     * The tunnel client the test drives: every read answers at once, and the
     * enable is held open by [enableGate], which is the whole race - the
     * reads that land while it runs are the ones under test.
     */
    private class FakeTunnelApi(context: Context) : TunnelApiClient(context) {
        /** Holds the enable open until the test releases it. */
        val enableGate = CompletableDeferred<Result>()
        /** What the gateway reports on the next status read. */
        var live = false

        override suspend fun status(): TunnelStatus =
            TunnelStatus(enabled = live, running = live)

        override suspend fun enable(
            token: String,
            shortId: String,
            customDomain: String,
            cfApiToken: String,
            cfAccountId: String,
            cfZone: String,
        ): Result = enableGate.await()

        override suspend fun tailscaleCheck(): TailscaleState =
            TailscaleState(
                installed = false,
                loggedIn = false,
                tunnelUrl = "",
                reachable = false,
            )
    }

    @Test
    fun `a second status read cannot repaint the starting label mid-enable`() {
        val controller: ActivityController<FragmentActivity> =
            Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val host = controller.get()
        val root = android.view.LayoutInflater.from(
            ContextThemeWrapper(host, R.style.AppTheme),
        ).inflate(R.layout.view_reachability, null)
        val api = FakeTunnelApi(host)
        // Main.immediate: every read the fakes answer without a dispatcher
        // switch runs inline, so the interleavings below are the order the
        // statements produce, not a race against a looper.
        val section = ReachabilitySection(
            host = host,
            scope = CoroutineScope(Dispatchers.Main.immediate),
            root = root,
            api = api,
        )
        section.attach()
        val state = root.findViewById<android.widget.TextView>(R.id.cf_state)

        // The cold open the section is built for: the gateway reports nothing
        // running, so the auto-start fires - and holds the enable open.
        section.refresh()
        assertEquals(
            "the auto-start must paint its Starting… label",
            host.getString(R.string.tunnel_connector_starting),
            state.text,
        )

        // The second read lands while the enable is still in flight, and the
        // gateway still reports nothing running. The line belongs to the
        // request, not to this read.
        api.live = false
        section.refresh()
        assertEquals(
            "a status read must not repaint the label while the enable runs",
            host.getString(R.string.tunnel_connector_starting),
            state.text,
        )

        // The enable lands, and the label follows the new state: the guard
        // holds the line for the request, not forever.
        api.live = true
        api.enableGate.complete(TunnelApiClient.Result.Ok("ok"))
        assertEquals(
            "the completed enable must repaint the label from the new status",
            host.getString(R.string.tunnel_connector_running),
            state.text,
        )
        controller.pause().stop().destroy()
    }
}