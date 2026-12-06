package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The dashboard's readiness wait must survive the fragment detaching while it
 * runs.
 *
 * The wait polls on a daemon thread named "dashboard-waiter". Navigating or
 * rotating away during the gateway's boot detaches the fragment mid-wait, and
 * every fragment-context read the thread made - requireContext() in
 * [waitForListener] and in `signInIfNeeded` - then threw
 * `IllegalStateException` on a thread with no handler, which takes the whole
 * process down (AGENTS.md 4.4).
 *
 * The proof is the thread, not the layout: a closed port keeps the waiter in
 * its 20 s poll loop, the activity is destroyed while it polls, and the
 * default uncaught-exception handler records whether the waiter threw. A
 * regression re-arms the exact crash - assertNull fails with the recorded
 * exception's class and message.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardWaiterDetachTest {

    private lateinit var controller: ActivityController<AppHostActivity>

    /** Whatever the waiter thread threw, captured off-thread and never rethrown. */
    private var thrown: Throwable? = null
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    @Before
    fun openDashboard() {
        // A port nothing listens on: the probe answers nothing for its whole
        // 20 s budget, so the waiter is still polling when the fragment goes.
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = closed.localPort
        closed.close()
        val config = GatewayConfig(ApplicationProvider.getApplicationContext<Context>())
        config.host = "127.0.0.1"
        config.port = port.toString()
        DashboardFragment.clearLastUrl(ApplicationProvider.getApplicationContext<Context>())

        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, cause ->
            if (thread.name == WAITER) thrown = cause
        }

        controller = Robolectric.buildActivity(AppHostActivity::class.java).setup()
        controller.get().showDashboard()
        controller.get().supportFragmentManager.executePendingTransactions()
        assertTrue(
            "the dashboard-waiter thread never started, so this proves nothing",
            waiters().isNotEmpty(),
        )
    }

    @After
    fun stopWaiter() {
        waiters().forEach { it.interrupt() }
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    }

    @Test
    fun `navigating away during the wait leaves the dashboard-waiter quiet`() {
        // The detach: the activity dies while the waiter is mid-poll, the
        // moment a rotation or a navigation away produces on a device.
        controller.pause().stop().destroy()

        // The loop re-reads the fragment context on its next pass, and it
        // passes every 250 ms. One poll interval is the whole exposure.
        Thread.sleep(800)

        waiters().forEach { it.interrupt() }
        assertNull(
            "the $WAITER thread threw after the fragment detached, on a thread " +
                "with no handler: the process dies with it",
            thrown,
        )
    }

    private fun waiters(): List<Thread> =
        Thread.getAllStackTraces().keys.filter { it.name == WAITER }

    private companion object {
        const val WAITER = "dashboard-waiter"
    }
}
