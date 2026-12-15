package go.ninerouter.app

import android.content.Context
import androidx.appcompat.view.ContextThemeWrapper
import androidx.fragment.app.FragmentActivity
import com.google.android.material.textfield.TextInputEditText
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
 * What the Tailscale card does with an actionUrl the phone cannot open.
 *
 * Cloudflare's — and Tailscale's — "needs action" answer carries a URL for a
 * browser. The gateway builds that URL, so a malformed or unhandled one is a
 * gateway answer this card receives, not an impossible input: the enable path
 * called `host.startActivity` with it directly, inside a coroutine whose
 * enclosing `try` has a `finally` and no `catch`, so the throwable escaped the
 * coroutine and killed the process. The identical call in [offerAction] has
 * always been wrapped, which is the shape this path is pinned to.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReachabilityTailscaleActionTest {

    /**
     * The tunnel client the test drives: every read answers at once, so
     * `Main.immediate` runs the whole enable inline.
     */
    private class FakeTunnelApi(context: Context) : TunnelApiClient(context) {
        /** What the enable answers with. */
        var enableResult: TunnelApiClient.Result = TunnelApiClient.Result.Ok("ok")

        override suspend fun tailscaleEnable(authKey: String): TunnelApiClient.Result =
            enableResult

        override suspend fun tailscaleCheck(): TailscaleState =
            TailscaleState(
                installed = true,
                loggedIn = false,
                tunnelUrl = "",
                reachable = true,
            )

        override suspend fun status(): TunnelStatus = TunnelStatus()
    }

    @Test
    fun `a malformed actionUrl is contained, not thrown`() {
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
        root.findViewById<TextInputEditText>(R.id.ts_key).setText("tskey-auth")
        api.enableResult = TunnelApiClient.Result.NeedsAction(
            message = "finish this step in your browser",
            actionUrl = "not a url",
        )

        // The click is the whole path: if the unguarded startActivity throws,
        // it throws out of here — the coroutine has no catch to absorb it.
        root.findViewById<android.widget.Button>(R.id.button_ts_enable).performClick()

        // The gateway's own message, painted: the branch ran to its end rather
        // than dying on the call that was supposed to precede it.
        assertEquals(
            "finish this step in your browser",
            root.findViewById<android.widget.TextView>(R.id.ts_error).text.toString(),
        )
        // And the toast offerAction raises, so the operator is told to go to a
        // browser rather than being left on a screen that says "action
        // required" with nothing to act on. The unguarded path raised none.
        assertEquals(
            "finish this step in your browser",
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast().toString(),
        )
        controller.pause().stop().destroy()
    }
}