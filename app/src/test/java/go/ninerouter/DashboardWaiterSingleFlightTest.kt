package go.ninerouter.app

import android.content.Context
import android.view.View
import android.webkit.WebView
import android.widget.Button
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * One dashboard-waiter thread, however many times retry is tapped.
 *
 * `loadDashboardWhenReady` spawned a fresh 20 s daemon thread per call with
 * no single-flight guard and no lifecycle cancellation, so three retry taps
 * left three waiters polling and each one `loadUrl`'d the WebView after the
 * view it was started for was gone.
 *
 * The proof is the thread count, not a behaviour: three retry clicks are
 * driven on the main thread, the pass counter waits out one poll interval so
 * an interrupted waiter has had to run, and the live waiters are counted the
 * way the detach test counts them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardWaiterSingleFlightTest {

    private lateinit var controller: ActivityController<AppHostActivity>

    @Before
    fun openDashboard() {
        DashboardFragment.waiterPollPasses = 0
        // A port nothing listens on: the probe answers nothing for its whole
        // 20 s budget, so every waiter this test starts stays live in its
        // poll loop until it is interrupted.
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = closed.localPort
        closed.close()
        val app = ApplicationProvider.getApplicationContext<Context>()
        GatewayConfig(app).host = "127.0.0.1"
        GatewayConfig(app).port = port.toString()
        DashboardFragment.clearLastUrl(app)

        controller = Robolectric.buildActivity(AppHostActivity::class.java).setup()
        controller.get().showDashboard()
        controller.get().supportFragmentManager.executePendingTransactions()
    }

    @After
    fun stopWaiter() {
        waiters().forEach { it.interrupt() }
        controller.close()
    }

    @Test
    fun `three retry taps leave at most one live dashboard-waiter`() {
        // Reach steady state first: the initial launch's waiter must have
        // completed a pass before the taps, or a cold first interval makes
        // the count read low on both the old code and the new.
        waitForPollPasses(DashboardFragment.waiterPollPasses)

        val retryButton = controller.get().findViewById<Button>(R.id.retry_button)
        retryButton.performClick()
        retryButton.performClick()
        retryButton.performClick()

        // An interrupted waiter needs one 250 ms pass to unwind: the
        // assertion below has teeth only after it had that chance.
        waitForPollPasses(DashboardFragment.waiterPollPasses + 4)

        val live = waiters()
        assertTrue(
            "${live.size} dashboard-waiter threads survived three retry taps",
            live.size <= 1,
        )
    }

    /** Waits until [target] poll passes have completed, or 5 s elapse. */
    private fun waitForPollPasses(target: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (
            DashboardFragment.waiterPollPasses < target &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(10)
        }
    }

    private fun waiters(): List<Thread> =
        Thread.getAllStackTraces().keys.filter { it.name == WAITER }

    private companion object {
        const val WAITER = "dashboard-waiter"
    }
}