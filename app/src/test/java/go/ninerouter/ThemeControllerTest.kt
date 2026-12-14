package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The app's own theme preference.
 *
 * What is pinned: a stored mode survives a process restart, an unknown
 * stored value falls back to the system rather than to dark, an unknown
 * write is refused rather than stored, and the dashboard note is the same
 * in every mode — the three-branch `when` this file used to carry stated a
 * mode dependency that did not exist.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThemeControllerTest {

    @Test
    fun `a mode round-trips`() {
        val controller = ThemeController(context())
        controller.mode = ThemeController.MODE_DARK
        assertEquals(ThemeController.MODE_DARK, controller.mode)
        // A fresh instance reads the store the way a process restart does.
        assertEquals(ThemeController.MODE_DARK, ThemeController(context()).mode)
    }

    @Test
    fun `an unknown stored mode falls back to the system`() {
        // The operator asked the OS; honouring a stale value they can no
        // longer see in the UI is worse than following the system.
        context().getSharedPreferences("app_theme", Context.MODE_PRIVATE)
            .edit()
            .putString("mode", "high-contrast")
            .commit()
        assertEquals(ThemeController.MODE_SYSTEM, ThemeController(context()).mode)
    }

    @Test
    fun `an unknown mode is refused, not stored`() {
        val controller = ThemeController(context())
        controller.mode = ThemeController.MODE_LIGHT
        controller.mode = "sepia"
        assertEquals(ThemeController.MODE_LIGHT, controller.mode)
    }

    @Test
    fun `the dashboard note is mode-independent`() {
        val controller = ThemeController(context())
        val notes = ThemeController.choices.associateWith { mode ->
            controller.mode = mode
            controller.dashboardThemeNote()
        }
        assertEquals(
            "the dashboard note must not depend on the app mode: $notes",
            1,
            notes.values.distinct().size,
        )
    }

    private fun context(): Context = ApplicationProvider.getApplicationContext()
}