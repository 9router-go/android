package go.ninerouter.app

import android.content.Context
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The bind card's Set button must not store a blank port.
 *
 * `validate()` skipped the port check for an empty value, so save wrote the
 * empty string and the toast said the address was set: the pill and the next
 * launch silently fell back to the default through `portOrDefault()`, one
 * restart away from the operator's edit doing nothing. A blank field is an
 * invalid port like any other non-number — rejecting it is the field's own
 * contract.
 *
 * The proof is the stored value: the port is pinned to a known value, the
 * field is emptied, Set is tapped, and the config is read back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsEmptyPortTest {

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
    fun `saving an empty port does not store the empty string`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val view = controller.get().findViewById<android.view.View>(android.R.id.content)
        val portInput = view.findViewById<com.google.android.material.textfield.TextInputEditText>(
            R.id.input_port,
        )
        portInput.setText("")
        view.findViewById<android.view.View>(R.id.button_save).performClick()

        assertEquals(
            "Set stored the blank port the field held",
            PINNED_PORT,
            GatewayConfig(app).port,
        )
    }

    private companion object {
        const val PINNED_PORT = "22222"
    }
}