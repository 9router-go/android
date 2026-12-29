package go.ninerouter.app

import android.content.Context
import android.widget.AutoCompleteTextView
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
 * The channel dropdown refuses anything that is not a real channel, and puts
 * the stored value back.
 *
 * `persistChannel` is the only writer of the stored channel: it runs on
 * every dropdown selection and on dismiss. The field is an
 * `AutoCompleteTextView`, so it accepts free text, and a typo
 * ("expreimental") or an empty field would otherwise be written over the
 * stored channel - and [UpdateConfig.accepts] would fall back to its
 * conservative "stable" answer, silently hiding experimental builds from
 * someone who asked for them, or blanking the choice entirely. The rule is
 * already in the code; this pins it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsChannelRestoreTest {

    private lateinit var controller: ActivityController<FragmentActivity>
    private lateinit var fragment: SettingsFragment
    private lateinit var channelInput: AutoCompleteTextView

    @Before
    fun launchSettings() {
        // Pin the stored channel before the fragment reads it into the field.
        UpdateConfig(ApplicationProvider.getApplicationContext<Context>()).channel =
            UpdateConfig.CHANNEL_STABLE
        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        fragment = SettingsFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
        val view = controller.get().findViewById<android.view.View>(android.R.id.content)
        channelInput = view.findViewById(R.id.input_channel)
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
    }

    /** The private writer, reached the way the dropdown listeners reach it. */
    private fun persistChannel() {
        SettingsFragment::class.java
            .getDeclaredMethod("persistChannel")
            .apply { isAccessible = true }
            .invoke(fragment)
    }

    private val storedChannel: String
        get() = UpdateConfig(ApplicationProvider.getApplicationContext<Context>()).channel

    @Test
    fun `an unrecognised channel entry is rejected and the stored channel restored`() {
        channelInput.setText("expreimental")
        persistChannel()
        assertEquals(
            "a typo must not overwrite the stored channel",
            UpdateConfig.CHANNEL_STABLE,
            storedChannel,
        )
        assertEquals(
            "the field must show the stored channel after a rejected edit",
            UpdateConfig.CHANNEL_STABLE,
            channelInput.text.toString(),
        )
    }

    @Test
    fun `an empty channel entry is rejected and the stored channel restored`() {
        channelInput.setText("")
        persistChannel()
        assertEquals(UpdateConfig.CHANNEL_STABLE, storedChannel)
        assertEquals(
            "the field must show the stored channel after a rejected edit",
            UpdateConfig.CHANNEL_STABLE,
            channelInput.text.toString(),
        )
    }

    @Test
    fun `a recognised channel entry is stored`() {
        channelInput.setText(UpdateConfig.CHANNEL_EXPERIMENTAL)
        persistChannel()
        assertEquals(UpdateConfig.CHANNEL_EXPERIMENTAL, storedChannel)
    }
}