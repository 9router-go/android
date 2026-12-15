package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * What Back does on a screen that is not Home.
 *
 * showAppScreen replaced the container without addToBackStack, so
 * backStackEntryCount stayed 0 and every non-Home screen fell through
 * onBackPressed's guard to super: Back from Settings, Logs or About finished
 * the activity instead of returning Home.
 *
 * The exit question still belongs to the root: Home's own first transaction
 * is not pushed, so the guard `currentScreen == HOME && backStackEntryCount
 * == 0` stays true there and Back at Home asks it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppHostBackStackTest {

    @Before
    fun `GatewayConfig holds the dead port before any attach`() {
        // buildActivity(...).setup() attaches HomeFragment, whose onViewCreated
        // fires the whole load stack through ApiClient's base URL from
        // GatewayConfig: unpinned that is 127.0.0.1:20130, the developer's live
        // gateway. Pin it, and prove the pin landed, before any attach.
        val deadPort = pinGatewayToDeadLoopbackPort()
        assertEquals(
            "GatewayConfig must hold the dead port before any fragment attaches",
            deadPort,
            pinnedGatewayPort(),
        )
    }

    @Test
    fun `back from Settings returns to Home instead of finishing the app`() {
        val controller: ActivityController<AppHostActivity> =
            Robolectric.buildActivity(AppHostActivity::class.java).setup()
        val activity = controller.get()

        activity.showAppScreen(AppHostActivity.AppScreen.SETTINGS)
        activity.supportFragmentManager.executePendingTransactions()
        assertEquals(
            "the Settings transaction was not pushed on the back stack",
            1,
            activity.supportFragmentManager.backStackEntryCount,
        )

        activity.onBackPressed()
        activity.supportFragmentManager.executePendingTransactions()

        assertFalse("Back from Settings finished the app", activity.isFinishing)
        assertTrue("Home was not restored by Back", activity.isHomeVisible())
        controller.close()
    }

    @Test
    fun `back at the root Home still asks the exit question`() {
        val controller: ActivityController<AppHostActivity> =
            Robolectric.buildActivity(AppHostActivity::class.java).setup()
        val activity = controller.get()
        activity.supportFragmentManager.executePendingTransactions()
        assertEquals(
            "Home's first transaction was pushed, so the root lost its exit question",
            0,
            activity.supportFragmentManager.backStackEntryCount,
        )

        activity.onBackPressed()
        activity.supportFragmentManager.executePendingTransactions()

        assertNotNull(
            "the back press did not ask the exit question",
            activity.supportFragmentManager.findFragmentByTag("dialog_exit"),
        )
        controller.close()
    }

    /** Home's fragment in the container, as the screen the operator sees it. */
    private fun AppHostActivity.isHomeVisible(): Boolean =
        supportFragmentManager.findFragmentByTag("app") is HomeFragment
}