package go.ninerouter.app

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.fragment.app.FragmentActivity
import go.ninerouter.app.R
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
 * The two conditional lines of the tunnel card, pinned at their gates.
 *
 * The stable-URL preview must show only in quick mode with a derivable
 * address while nothing is live: while the tunnel runs, the live address is
 * already on the card above, and a second line describing an address that is
 * not the one being served is worse than no line. The rotation notice must
 * show only while the tunnel is live and the gateway actually reported a
 * change: a previous address on a stopped tunnel is stale from an earlier
 * session, and pointing the operator at it would have them fix a client that
 * is already gone. Both rules live in one boolean each; this pins them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReachabilityPreviewGatesTest {

    /** Every read answers at once; nothing here drives a start. */
    private class FakeTunnelApi(context: Context) : TunnelApiClient(context) {
        var statusValue = TunnelStatus()
        override suspend fun status(): TunnelStatus = statusValue
        override suspend fun enable(
            token: String,
            shortId: String,
            customDomain: String,
            cfApiToken: String,
            cfAccountId: String,
            cfZone: String,
        ): Result = Result.Refused("test never starts a tunnel")
        override suspend fun tailscaleCheck(): TailscaleState =
            TailscaleState(installed = false, loggedIn = false, tunnelUrl = "", reachable = false)
    }

    private class Fixture(
        val controller: ActivityController<FragmentActivity>,
        val root: View,
        val api: FakeTunnelApi,
        val section: ReachabilitySection,
    )

    private fun fixture(): Fixture {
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
        return Fixture(controller, root, api, section)
    }

    private fun preview(root: View): TextView =
        root.findViewById(R.id.tunnel_stable_url_preview)

    private fun notice(root: View): TextView =
        root.findViewById(R.id.tunnel_rotated_notice)

    @Test
    fun `the preview shows the derived address while quick and stopped`() {
        val f = fixture()
        f.api.statusValue = TunnelStatus(shortId = "abc")
        f.section.refresh(autoStart = false)
        assertEquals(
            "quick mode with a derivable address must preview it",
            View.VISIBLE,
            preview(f.root).visibility,
        )
        assertEquals(
            "the preview must name the address the fields derive",
            f.controller.get().getString(
                R.string.tunnel_stable_url_preview,
                "https://rabc.abc-tunnel.us",
            ),
            preview(f.root).text.toString(),
        )
        f.controller.pause().stop().destroy()
    }

    @Test
    fun `the preview hides while the tunnel is live`() {
        val f = fixture()
        f.api.statusValue = TunnelStatus(
            enabled = true,
            running = true,
            shortId = "abc",
            tunnelUrl = "https://live.trycloudflare.com",
        )
        f.section.refresh(autoStart = false)
        assertEquals(
            "a running tunnel already shows its live address; the preview must not",
            View.GONE,
            preview(f.root).visibility,
        )
        f.controller.pause().stop().destroy()
    }

    @Test
    fun `the preview hides in a mode whose address is fixed`() {
        val f = fixture()
        f.api.statusValue = TunnelStatus(shortId = "abc")
        // A named tunnel's hostname is set on the Cloudflare side; there is no
        // mapping-service address to preview from.
        f.root.findViewById<android.widget.RadioGroup>(R.id.tunnel_mode_group)
            .check(R.id.tunnel_mode_named)
        f.section.refresh(autoStart = false)
        assertEquals(
            "a fixed-address mode must not preview a mapping-service address",
            View.GONE,
            preview(f.root).visibility,
        )
        f.controller.pause().stop().destroy()
    }

    @Test
    fun `the rotation notice names the previous address only while live`() {
        val f = fixture()
        f.api.statusValue = TunnelStatus(
            enabled = true,
            running = true,
            tunnelUrl = "https://new.trycloudflare.com",
            previousUrl = "https://old.trycloudflare.com",
        )
        f.section.refresh(autoStart = false)
        assertEquals(
            "a live rotation must name the address that went stale",
            View.VISIBLE,
            notice(f.root).visibility,
        )
        assertEquals(
            "the notice must carry the previous address",
            f.controller.get().getString(
                R.string.tunnel_rotated_notice,
                "https://old.trycloudflare.com",
            ),
            notice(f.root).text.toString(),
        )
        f.controller.pause().stop().destroy()
    }

    @Test
    fun `the rotation notice stays hidden on a stopped tunnel`() {
        val f = fixture()
        f.api.statusValue = TunnelStatus(
            tunnelUrl = "https://new.trycloudflare.com",
            previousUrl = "https://old.trycloudflare.com",
        )
        f.section.refresh(autoStart = false)
        assertEquals(
            "a previous address on a stopped tunnel is stale and must not be shown",
            View.GONE,
            notice(f.root).visibility,
        )
        f.controller.pause().stop().destroy()
    }
}