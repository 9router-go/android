package go.ninerouter.app

import android.content.Context
import androidx.appcompat.view.ContextThemeWrapper
import androidx.fragment.app.FragmentActivity
import go.ninerouter.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * What a refusal does to the card around it.
 *
 * Every failure branch used to hand `render` a status carrying only the
 * error — a fresh state with no addresses in it. The card then blanked the
 * live address, hid the rotation notice, and the request's completion path
 * painted the state line from `lastKnownLive`, so an operator read
 * "Running" over an address that had just been erased. [showError] is the
 * one paint a refusal earns; this pins it with the enable path, the
 * refusal the acceptance case names.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReachabilityRefusedEnableTest {

    /**
     * The tunnel client the test drives. Main.immediate answers every read
     * inline, so the order the statements produce is the order the card
     * paints in: one live status (the tunnel that is already up), then the
     * not-live read the toggle button makes, then the refused enable.
     */
    private class FakeTunnelApi(context: Context) : TunnelApiClient(context) {
        var reads = 0
        val liveUrl = "https://live-address.example.trycloudflare.com"

        override suspend fun status(): TunnelStatus =
            if (reads++ == 0) {
                TunnelStatus(enabled = true, running = true, tunnelUrl = liveUrl, mode = "quick")
            } else {
                TunnelStatus()
            }

        override suspend fun enable(
            token: String,
            shortId: String,
            customDomain: String,
            cfApiToken: String,
            cfAccountId: String,
            cfZone: String,
        ): TunnelApiClient.Result =
            TunnelApiClient.Result.Refused("enable Require login first")

        override suspend fun tailscaleCheck(): TailscaleState =
            TailscaleState(
                installed = false,
                loggedIn = false,
                tunnelUrl = "",
                reachable = true,
            )
    }

    @Test
    fun `a refused enable leaves the live address and the Running state on screen`() {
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
        // The card as the gateway reports it: a tunnel is up, and its
        // address is on screen.
        section.refresh()
        val url = root.findViewById<android.widget.TextView>(R.id.cf_url)
        val state = root.findViewById<android.widget.TextView>(R.id.cf_state)
        assertEquals(api.liveUrl, url.text.toString())
        assertEquals(
            host.getString(R.string.tunnel_connector_running),
            state.text.toString(),
        )

        // The toggle reads not-live and starts the form's quick tunnel; the
        // gateway refuses it.
        root.findViewById<android.widget.Button>(R.id.button_cf_toggle).performClick()

        assertEquals(
            "the live address must survive a refused enable",
            api.liveUrl,
            url.text.toString(),
        )
        assertEquals(
            "the state line must survive a refused enable",
            host.getString(R.string.tunnel_connector_running),
            state.text.toString(),
        )
        assertEquals(
            "the address must stay visible, not go GONE",
            android.view.View.VISIBLE,
            url.visibility,
        )
        val error = root.findViewById<android.widget.TextView>(R.id.tunnel_error)
        assertTrue(
            "the refusal must be painted: ${error.text}",
            error.visibility == android.view.View.VISIBLE &&
                error.text.isNotEmpty(),
        )
        controller.pause().stop().destroy()
    }
}