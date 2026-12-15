package go.ninerouter.app

import android.os.Looper
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import java.time.Duration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * Back with the drawer open, which is the gesture every operator reads as
 * "close the drawer".
 *
 * DrawerLayout consumes no back press itself, and onBackPressed had no drawer
 * branch: with the drawer open, Back at Home raised the exit dialog over it
 * and Back anywhere else finished the activity. The drawer is opened without
 * animation so the fixture is deterministic under Robolectric's paused looper -
 * `openDrawer(child, false)` moves the drawer straight to its open offset.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppHostBackDrawerTest {

    @Test
    fun `back with the drawer open closes the drawer instead of leaving`() {
        val controller: ActivityController<AppHostActivity> =
            Robolectric.buildActivity(AppHostActivity::class.java).setup()
        val activity = controller.get()

        val drawer = activity.findViewById<DrawerLayout>(R.id.drawer_layout)
        // The nav panel is the drawer: the second child, the only one carrying
        // layout_gravity="start".
        drawer.openDrawer(drawer.getChildAt(1), false)
        assertTrue("fixture: the drawer did not open", drawer.isDrawerOpen(GravityCompat.START))

        activity.onBackPressed()
        activity.supportFragmentManager.executePendingTransactions()

        assertFalse(
            "Back with the drawer open finished the activity",
            activity.isFinishing,
        )
        assertNull(
            "Back with the drawer open raised the exit dialog over it",
            activity.supportFragmentManager.findFragmentByTag("dialog_exit"),
        )
        // The close animates, and a settle needs draw frames a JVM does not
        // produce. What advances it is DrawerLayout's own computeScroll,
        // which is what a draw frame calls: the clock is stepped forward
        // between frames exactly as the animation runs on a device.
        repeat(40) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(20))
            drawer.computeScroll()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertFalse(
            "the drawer was still open after Back",
            drawer.isDrawerOpen(GravityCompat.START),
        )
        controller.close()
    }
}