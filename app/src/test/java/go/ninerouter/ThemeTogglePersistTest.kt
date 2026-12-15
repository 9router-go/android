package go.ninerouter.app

import androidx.appcompat.app.AppCompatDelegate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The account menu's theme toggle writes the theme state it changes.
 *
 * The toggle called AppCompatDelegate.setDefaultNightMode and nothing else, so
 * `app_theme` kept the previous mode: the next process start re-applied the
 * mode the operator had just left, and the Settings theme row showed a mode
 * that was no longer live. ThemeController owns that mode now, and the toggle
 * writes it before it moves the delegate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemeTogglePersistTest {

    /**
     * The default night mode is process-global state, and the app applies the
     * stored one at start; leaving it flipped would leak into the next test's
     * activity in this JVM.
     */
    @After
    fun restoreDayMode() {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        ThemeController(RuntimeEnvironment.getApplication()).mode = ThemeController.MODE_LIGHT
    }

    @Test
    fun `the theme toggle stores the mode it made live`() {
        val controller = Robolectric.buildActivity(AppHostActivity::class.java).setup()
        val activity = controller.get()

        // Light mode, so the toggle's branch offers dark. The stored mode
        // starts wherever the previous test left it: pin it, then toggle.
        ThemeController(activity).mode = ThemeController.MODE_LIGHT
        activity.toggleTheme()

        assertEquals(
            ThemeController.MODE_DARK,
            ThemeController(activity).mode,
        )
        controller.pause().stop().destroy()
    }
}