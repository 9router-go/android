package go.ninerouter.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * A link the phone has no app for says so.
 *
 * `ChangelogDialog.openLink` wrapped the start in `runCatching` with no catch,
 * so a release link with no browser registered, or a malformed href, did
 * nothing at all - the "a row that looks actionable but does nothing is worse"
 * shape the codebase rejects elsewhere. The failure now surfaces as a toast.
 *
 * Robolectric's own shadows do not enforce the platform's unresolvable-intent
 * refusal: an ACTION_VIEW with no registered handler starts "successfully" and
 * no exception reaches the guard. The host below stands in for the phone -
 * `startActivityForResult` answers the way a device with no browser does, the
 * same shape [GatewayRestartDeliveryTest] uses for a backgrounded app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChangelogOpenLinkTest {

    /** A phone with no app registered for ACTION_VIEW. */
    private class NoHandlerActivity : FragmentActivity() {
        override fun startActivity(intent: Intent) {
            throw ActivityNotFoundException("No Activity found to handle Intent ${intent.action}")
        }

        override fun startActivity(intent: Intent, options: Bundle?) {
            throw ActivityNotFoundException("No Activity found to handle Intent ${intent.action}")
        }

        override fun startActivityFromFragment(fragment: Fragment, intent: Intent, requestCode: Int) {
            throw ActivityNotFoundException("No Activity found to handle Intent ${intent.action}")
        }

        override fun startActivityFromFragment(
            fragment: Fragment,
            intent: Intent,
            requestCode: Int,
            options: Bundle?,
        ) {
            throw ActivityNotFoundException("No Activity found to handle Intent ${intent.action}")
        }
    }

    private lateinit var controller: ActivityController<NoHandlerActivity>

    @After
    fun destroyHost() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
    }

    @Test
    fun `a link with no handler says so`() {
        controller = Robolectric.buildActivity(NoHandlerActivity::class.java).setup()
        val dialog = ChangelogDialog()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, dialog, "changelog")
            .commitNowAllowingStateLoss()

        dialog.openLinkForTest("https://example.invalid/release")

        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            "nothing surfaced the failure",
            "Could not open the link — no app on this phone handles it.",
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast()?.toString(),
        )
    }
}