package go.ninerouter.app

import android.content.Context
import android.widget.TextView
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
 * A status read fills only the fields the operator has not typed into.
 *
 * `render()` writes the gateway's own values back into the form so a restart
 * does not make the operator re-enter them - but each field is filled only
 * when it is empty. Overwriting what they typed with the same value from the
 * gateway loses the caret and reads as the field fighting back, and mid-edit
 * it can replace a correction the operator is in the middle of making. The
 * guard is [ReachabilitySection]'s `fillIfEmpty`; this pins both halves: a
 * pre-typed field keeps its text, a blank field receives the value.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReachabilityFillGuardTest {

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
        val root: android.view.View,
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

    private fun field(root: android.view.View, id: Int): TextInputEditText =
        root.findViewById(id)

    @Test
    fun `a pre-typed field keeps its text when the gateway reports a value`() {
        val f = fixture()
        val token = field(f.root, R.id.field_token)
        token.setText("operator-typed-token")
        f.api.statusValue = TunnelStatus(
            token = "gateway-token",
            shortId = "abc",
        )
        f.section.refresh(autoStart = false)
        assertEquals(
            "a status read must not overwrite what the operator typed",
            "operator-typed-token",
            token.text.toString(),
        )
        f.controller.pause().stop().destroy()
    }

    @Test
    fun `a blank field receives the value the gateway reports`() {
        val f = fixture()
        f.api.statusValue = TunnelStatus(
            token = "gateway-token",
            shortId = "abc",
        )
        f.section.refresh(autoStart = false)
        assertEquals(
            "an untouched field must come back after a restart",
            "gateway-token",
            field(f.root, R.id.field_token).text.toString(),
        )
        assertEquals(
            "an untouched field must come back after a restart",
            "abc",
            field(f.root, R.id.field_shortid).text.toString(),
        )
        f.controller.pause().stop().destroy()
    }

    @Test
    fun `a blank gateway value does not blank a field the operator filled`() {
        val f = fixture()
        val token = field(f.root, R.id.field_token)
        token.setText("operator-typed-token")
        // The gateway's tunnel object carries no token on this read.
        f.api.statusValue = TunnelStatus(shortId = "abc")
        f.section.refresh(autoStart = false)
        assertEquals(
            "an empty report must not erase the field",
            "operator-typed-token",
            token.text.toString(),
        )
        f.controller.pause().stop().destroy()
    }
}