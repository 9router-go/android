package go.ninerouter.app

import android.widget.LinearLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Every switch this form builds in code is named for a screen reader.
 *
 * [SwitchLabelForScanTest] scans the layouts: a MaterialSwitch there must carry
 * `android:text`, `android:contentDescription`, or a `labelFor` pointing at it.
 * The dashboard's security rows never reach a layout — `row()` builds its
 * MaterialSwitch in code, so the XML route is unavailable and the scan cannot
 * see them, and nothing else named them either. TalkBack announced "switch,
 * off" with no field name, on the one screen where the field name is the whole
 * point: Require login and Require API key are what the operator came to the
 * password card to read.
 *
 * The row already knows its title — it draws it beside the switch — so the
 * switch is named from that title rather than from a second string that could
 * drift from it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CodeBuiltSwitchLabelTest {
    private lateinit var context: android.content.Context

    @Test
    fun `the require-login switch is named`() {
        val section = section()
        section.showForTest(DashboardSettings(requireLogin = true, requireApiKey = false))

        val requireLogin = section.checkboxes.first { it.isChecked }
        assertEquals(
            "the switch built in code must announce the row's title",
            context.getString(R.string.ds_require_login),
            requireLogin.contentDescription,
        )
    }

    @Test
    fun `the require-api-key switch is named`() {
        val section = section()
        section.showForTest(DashboardSettings(requireLogin = false, requireApiKey = true))

        val requireApiKey = section.checkboxes.first { it.isChecked }
        assertEquals(
            "the switch built in code must announce the row's title",
            context.getString(R.string.ds_require_api_key),
            requireApiKey.contentDescription,
        )
    }

    private fun section(): DashboardSettingsSection {
        // A themed context: the MaterialSwitch the form's rows carry requires
        // an AppCompat theme, the same wrapper SettingsSaveClearsBarTest uses.
        val themed = androidx.appcompat.view.ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.AppTheme,
        )
        context = themed
        return DashboardSettingsSection(
            context,
            CoroutineScope(Dispatchers.Unconfined),
            // Never called: showForTest builds from the baseline it is handed,
            // so the store only needs to exist.
            DashboardSettingsStore(ApiClient(context)),
            LinearLayout(context),
            LinearLayout(context),
        )
    }
}