package go.ninerouter.app

import android.view.View
import androidx.fragment.app.FragmentActivity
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
 * The dashboard form's Save/Discard bar appears the moment a control changes.
 *
 * This is the regression for the defect that made the whole dashboard form
 * unsaveable: every `Editor` exposed an `onChange` callback, and nothing ever
 * invoked it. A control reported its change into a lambda nobody called, the
 * bar stayed hidden, and the only way to write a setting back was the Save
 * button inside the bar that would not appear. The checkbox still ticked, so
 * nothing looked broken - the edit was simply lost on the next reload.
 *
 * Toggling a box is the assertion: the bar becomes visible, and an untouched
 * screen keeps it hidden.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SaveBarVisibilityTest {

    @Test
    fun `toggling a switch shows the save bar`() {
        val controller: ActivityController<FragmentActivity> =
            Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = SettingsFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
        val section = fragment.dashboardSettings
        assertTrue("the dashboard has no settings section", section != null)
        // The section loads its values over IO and only then builds its rows,
        // so a fresh attach has nothing to toggle yet. Populate the form with a
        // known baseline synchronously — this test pins the save bar's response
        // to a toggle, not the load path, which the store test covers.
        section.showForTest(DashboardSettings(requireLogin = true, requireApiKey = false))
        val requireLogin = section.checkboxes.first()
        assertTrue("the form has no toggles to switch", requireLogin != null)
        val before = requireLogin.isChecked
        // An untouched form has nothing to save, so the bar is hidden; that is
        // the delta rule, not a defect.
        assertEquals(View.GONE, section.saveBarVisibility())
        requireLogin.isChecked = !before
        assertEquals(View.VISIBLE, section.saveBarVisibility())
        // Toggling back clears the delta again, so the bar goes away rather
        // than offering to save a change that no longer exists.
        requireLogin.isChecked = before
        assertEquals(View.GONE, section.saveBarVisibility())
        controller.pause().stop().destroy()
    }
}
