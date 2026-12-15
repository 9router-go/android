package go.ninerouter.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import android.view.View
import androidx.fragment.app.FragmentActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * One GatewayConfig per poll tick, not five.
 *
 * [HomeFragment.applyStatus] runs once a second and used to build
 * `GatewayConfig(requireContext())` at every read - two for the address-card
 * signature, one per [HomeFragment.renderAddresses] call and one for the
 * hero, plus the edge's loads - all on the main thread. The fix builds it once
 * at the top and passes it down; renderAddresses already took the parameter,
 * so no new shape was needed.
 *
 * The count is taken with a ContextWrapper standing in as the activity's base
 * context: every GatewayConfig construction resolves the same prefs file
 * through it. It counts only constructions whose stack runs through
 * `applyStatus`, because the request-path clients build theirs off-thread for
 * the same prefs file on the same ticks and would inflate the count of a tick
 * that is correct.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeApplyStatusConfigCountTest {

    private lateinit var app: Context

    /** The base context of the test's host activity: one handle per tick construction. */
    private class CountingContext(base: Context) : ContextWrapper(base) {
        var tickHandles = 0
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            if (name == "gateway_config" && onPollTick()) tickHandles++
            return super.getSharedPreferences(name, mode)
        }
        /** True on a construction the poll tick itself performs. */
        private fun onPollTick(): Boolean =
            Thread.currentThread().stackTrace.any {
                it.className == "go.ninerouter.app.HomeFragment" && it.methodName == "applyStatus"
            }
    }

    /** Host that hands its base context to [CountingContext] as it attaches. */
    private class CountingActivity : FragmentActivity() {
        lateinit var counting: CountingContext
        override fun attachBaseContext(base: Context) {
            counting = CountingContext(base)
            super.attachBaseContext(counting)
        }
    }

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        // An unroutable port: the reads the ticks make fail fast rather than
        // reach a gateway actually listening on this workstation.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = "1"
        }
    }

    @After
    fun tearDown() {
        // Leave the production defaults behind: these preferences are shared
        // with every other test class in this JVM.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    private fun <T> withHome(body: (View, HomeFragment, CountingContext) -> T): T {
        val controller: ActivityController<CountingActivity> =
            Robolectric.buildActivity(CountingActivity::class.java).setup()
        val counting = controller.get().counting
        val fragment = HomeFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "home")
            .commitNowAllowingStateLoss()
        // The poller the fragment starts on resume posts its own applyStatus
        // once a second from a background thread and would race the counted
        // ticks; pausing the host interrupts that thread.
        controller.pause().stop()
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        val root = fragment.requireView()
        val result = body(root, fragment, counting)
        controller.pause().stop().destroy()
        return result
    }

    @Test
    fun `one poll tick constructs exactly one GatewayConfig`() {
        withHome { _, fragment, counting ->
            // Stopped ticks: the first has no edge behind it, so applyStatus
            // builds nothing beyond the one handle.
            counting.tickHandles = 0
            fragment.applyStatusForTest(false)
            assertEquals("the first tick", 1, counting.tickHandles)

            counting.tickHandles = 0
            fragment.applyStatusForTest(false)
            assertEquals("a stopped tick", 1, counting.tickHandles)

            // The stopped→running edge: the one handle covers the signature,
            // the address rows and the hero alike.
            fragment.applyStatusForTest(true)

            counting.tickHandles = 0
            fragment.applyStatusForTest(false)
            assertEquals("the running-to-stopped edge", 1, counting.tickHandles)

            counting.tickHandles = 0
            fragment.applyStatusForTest(false)
            assertEquals("a steady stopped tick", 1, counting.tickHandles)

            // Steady running ticks: the address gate is closed within the
            // interval, so the only gateway-config work is the one handle.
            fragment.applyStatusForTest(true)
            counting.tickHandles = 0
            fragment.applyStatusForTest(true)
            assertEquals("a steady running tick", 1, counting.tickHandles)

            counting.tickHandles = 0
            fragment.applyStatusForTest(true)
            assertEquals("a repeated running tick", 1, counting.tickHandles)
        }
    }
}