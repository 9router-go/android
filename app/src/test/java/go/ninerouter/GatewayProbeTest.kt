package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The readiness probe must leave the caller's thread.
 *
 * `HttpURLConnection` blocks, and a caller inside a fragment's
 * `lifecycleScope.launch` is on the main thread, where Android refuses the call
 * with `NetworkOnMainThreadException`. Caught and read as "no answer", that
 * turned a readiness wait into a 20-second stall followed by "the gateway did
 * not come up" about a gateway that was answering the whole time.
 *
 * Asserting the verdict alone would not catch it: a refused connection and a
 * refused thread both answer `false`. What distinguishes them is whether the
 * call went through a dispatcher at all, which is what this pins.
 *
 * The port is pinned to one this test binds and closes, so nothing here
 * depends on the machine's own gateway (AGENTS.md §7: tests are deterministic
 * and offline). The default port 20130 is exactly what a dev box has a live
 * 9router-go listening on: against it the dispatch reaches a real HTTP
 * answer, and a verdict assertion would pass here and fail in CI for the
 * wrong reason. `DashboardWaiterDetachTest` pins its closed port the same way.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayProbeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Counts how many times the work was handed to it. */
    private class CountingDispatcher : CoroutineDispatcher() {
        val dispatches = AtomicInteger(0)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches.incrementAndGet()
            block.run()
        }
    }

    @Test
    fun `the health probe is dispatched through the given dispatcher`() =
        kotlinx.coroutines.runBlocking {
            // A port this test binds and closes, so the probe dials a dead one
            // instead of whatever listens on this machine's default (20130).
            val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val deadPort = closed.localPort
            closed.close()
            GatewayConfig(context).apply {
                host = "127.0.0.1"
                port = deadPort.toString()
            }

            val dispatcher = CountingDispatcher()

            GatewayProbe.answers(
                context = context,
                dispatcher = dispatcher,
            )

            // The verdict is deliberately not asserted: the probe now reaches
            // only the closed port this test pinned, so a verdict would say
            // nothing about the dispatcher. What it does say is whether the
            // call went through the dispatcher instead of running on the
            // caller's thread.
            assertEquals(
                "the probe has to run off the caller's thread",
                1,
                dispatcher.dispatches.get(),
            )
        }
}
