package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The words the foreground-service notification actually carries.
 *
 * `GatewayService.onStartCommand` posts the notification before the child is
 * launched — it has to be up within five seconds of `startForegroundService` —
 * and it is the only text on screen until the first read replaces it. Every
 * one of those state strings is read with `getString(R.string.…)` and no format
 * argument, and Android's `Resources.getString(int)` returns the raw resource
 * text: only `getString(int, Object…)` runs `String.format`. A placeholder in
 * one of these strings therefore reaches the operator literally, which is what
 * `gateway_starting` did — the notification read "Gateway %1$s starting…"
 * until the gateway came up.
 *
 * Pinned as exact values rather than "contains no `%`": an unfilled `%1$s`
 * and a `String.format` applied to it are two different wrong renderings
 * ("Gateway %1$s starting…" and "Gateway null starting…"), and both must fail
 * here. The four sibling states ride along because they are the same family
 * of call sites — the placeholder came back once already.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayNotificationTextTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `the gateway state strings read as prose rather than an unfilled placeholder`() {
        val states = mapOf(
            R.string.gateway_starting to "Gateway starting…",
            R.string.gateway_running to "Gateway running",
            R.string.gateway_restarting to "Applying the new address…",
            R.string.gateway_stopped to "Gateway stopped",
            R.string.gateway_failed to "Gateway failed to start",
        )
        states.forEach { (id, want) ->
            assertEquals(
                "state string ${context.resources.getResourceName(id)} is read with no format " +
                    "argument, so a placeholder in it reaches the operator verbatim",
                want,
                context.getString(id),
            )
        }
    }

    /**
     * The same sentence, read the way [android.app.Notification] reads it:
     * through the text the service hands [GatewayNotification.build], so a
     * regression in the wiring — not only in the resource — fails here.
     */
    @Test
    fun `the notification the service posts carries the starting sentence`() {
        val text = context.getString(R.string.gateway_starting)
        val notification = GatewayNotification.build(
            context,
            text,
            GatewayNotification.contentIntent(context),
            GatewayNotification.stopIntent(context),
        )

        assertEquals("Gateway starting…", text)
        assertEquals("Gateway starting…", notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
    }

    /**
     * The state line wraps instead of being clipped to one row in the shade.
     *
     * The bind/restarting sentence is longer than one row at the shade's
     * collapsed width, and `setContentText` alone truncates it with nothing
     * saying what was cut — the sentence is the operator's only account of
     * why the tunnels went down. `BigTextStyle` is what buys the expanded
     * form; the channel is IMPORTANCE_LOW, so the style changes no alert
     * behaviour. Without it the extras carry no big text at all, which is
     * also what makes this test fail on the plain `setContentText` build.
     */
    @Test
    fun `a long state line survives the shade`() {
        val text = context.getString(R.string.gateway_restarting)
        val notification = GatewayNotification.build(
            context,
            text,
            GatewayNotification.contentIntent(context),
            GatewayNotification.stopIntent(context),
        )

        assertEquals(
            "the state line is clipped to one row in the shade without a BigTextStyle",
            text,
            shadowOf(notification).bigText,
        )
        assertEquals(
            "android.app.Notification\$BigTextStyle",
            notification.extras.getString(android.app.Notification.EXTRA_TEMPLATE),
        )
    }
}