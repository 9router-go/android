package go.ninerouter.app

import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputEditText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The port's range is asserted before the press, not after.
 *
 * `refreshValidation` is the live check the README advertises — a port outside
 * 1024..65535 is rejected before the press — and it is the only thing standing
 * between a tap on Set and a bind the gateway cannot take: lower ports need
 * root, which an app cannot have. SettingsEmptyPortTest pins the blank field
 * and SettingsDeltaTest the adjacent edges; the range itself was unasserted —
 * dropping the 1024 floor to 1 failed no suite while a privileged port sailed
 * through to the save.
 *
 * The proof is the field's own state for each vector: 80 and 70000 light the
 * message and take Set inert, 20130 clears both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsPortValidationTest {

    private lateinit var controller: ActivityController<FragmentActivity>
    private lateinit var previous: String

    @Before
    fun launchSettings() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val config = GatewayConfig(app)
        previous = config.port
        config.port = PINNED_PORT

        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = SettingsFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
    }

    @After
    fun restorePort() {
        GatewayConfig(ApplicationProvider.getApplicationContext<Context>()).port = previous
        controller.close()
    }

    @Test
    fun `a valid port shows no problem and keeps Set live`() {
        val view = controller.get().findViewById<View>(android.R.id.content)
        assertEquals(View.GONE, view.findViewById<TextView>(R.id.validation_text).visibility)
        assertTrue(view.findViewById<Button>(R.id.button_save).isEnabled)
    }

    @Test
    fun `the range is asserted for every vector before the press`() {
        val view = controller.get().findViewById<View>(android.R.id.content)
        val port = view.findViewById<TextInputEditText>(R.id.input_port)
        val validation = view.findViewById<TextView>(R.id.validation_text)
        val save = view.findViewById<Button>(R.id.button_save)

        port.setText("80")
        assertEquals(View.VISIBLE, validation.visibility)
        assertTrue(validation.text.toString().contains("1024"))
        assertFalse(save.isEnabled)

        port.setText("70000")
        assertEquals(View.VISIBLE, validation.visibility)
        assertFalse(save.isEnabled)

        port.setText(PINNED_PORT)
        assertEquals(View.GONE, validation.visibility)
        assertTrue(save.isEnabled)
    }

    private companion object {
        const val PINNED_PORT = "20130"
    }
}