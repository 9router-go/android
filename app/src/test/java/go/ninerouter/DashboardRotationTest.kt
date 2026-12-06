package go.ninerouter.app

import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The dashboard's App button against a rotation, which is where the exit
 * listener stopped mattering.
 *
 * The dashboard fragment survives a rotation and is restored by the host, but
 * `onExitListener` is a plain field the framework never saves: the restored
 * fragment reached the App button with no listener attached and the tap did
 * nothing, leaving the operator on a dashboard with no way back to the app.
 * `showDashboard` set it only when it created a *new* fragment, and a rotation
 * always finds the restored one.
 *
 * The rotation is produced by Robolectric's `recreate()`, the same
 * destroy-plus-save-state cycle the device performs, so the regression is the
 * one the operator makes and not a hand-built one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardRotationTest {

    @Test
    fun `the App button still leaves the dashboard after a rotation`() {
        val controller: ActivityController<AppHostActivity> =
            Robolectric.buildActivity(AppHostActivity::class.java).setup()
        val opened = controller.get()
        opened.showDashboard()
        opened.supportFragmentManager.executePendingTransactions()
        assertEquals(View.GONE, opened.findViewById<View>(R.id.app_bar).visibility)

        controller.recreate()
        val recreated = controller.get()
        recreated.supportFragmentManager.executePendingTransactions()
        assertNotNull(
            "the dashboard did not survive the rotation",
            recreated.supportFragmentManager.findFragmentByTag("dashboard"),
        )
        assertEquals(
            View.GONE,
            recreated.findViewById<View>(R.id.app_bar).visibility,
        )

        recreated.findViewById<View>(R.id.dash_app_btn).performClick()

        assertEquals(
            "the App button did nothing: the restored dashboard had no exit listener",
            View.VISIBLE,
            recreated.findViewById<View>(R.id.app_bar).visibility,
        )
        controller.close()
    }
}