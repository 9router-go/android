package go.ninerouter.app

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * How long the stop waits for the child to exit after the shutdown was
 * requested.
 *
 * The gateway's graceful stop is a 0.5s pre-delay plus a 20s budget
 * (`server.Shutdown` 5s + pool close + usage flush 3s). A wait shorter than
 * that budget reaches `destroy()` - SIGKILL - while the child is still
 * draining, which is the cut SQLite write the shutdown request exists to
 * prevent: the app's own teardown fired at ~11s on a drain slower than ~9s.
 *
 * The assertion is on the (timeout, unit) the service hands the child, read
 * off a recording process driven through the real stop command path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayStopExitBudgetTest {

    /**
     * A port nothing answers on.
     *
     * The stop dials the address the child was recorded against, and the
     * tunnel teardown dials the configured one. The workstation often has a
     * real gateway on 20130, and a stop aimed there would ask it to shut
     * down - so both are pointed at a dead port for the length of the run.
     */
    private val deadPort = "21999"

    /** The child the stop waits on, recording what it was asked to wait. */
    private class RecordingProcess : Process() {
        val waited = AtomicReference<Pair<Long, TimeUnit>>()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waited.set(timeout to unit)
            return true
        }
        override fun waitFor(): Int = 0
        // Alive for the whole run: InstanceRegistry hands the stop the child
        // only while it is alive, which is the claim the launch recorded.
        override fun isAlive(): Boolean = true
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
    }

    private val child = RecordingProcess()

    /** The port the configuration carries between the save and the restore. */
    private var configuredPort: String? = null

    @Before
    fun recordAChildAgainstADeadPort() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        configuredPort = GatewayConfig(app).port
        GatewayConfig(app).port = deadPort
        InstanceRegistry.remove()
        InstanceRegistry.put(child, "127.0.0.1", deadPort.toInt())
    }

    @After
    fun restoreThePortAndClearTheClaim() {
        InstanceRegistry.remove()
        configuredPort?.let { GatewayConfig(ApplicationProvider.getApplicationContext<Context>()).port = it }
    }

    @Test
    fun `the exit wait outlasts the gateway graceful drain budget`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        // The stop command the way the framework hands it to the service: the
        // command path then runs the stop on its own thread against the child
        // recorded in @Before, with every call before the wait aimed at the
        // dead port.
        val controller = Robolectric.buildService(GatewayService::class.java).create()
        controller.get().onStartCommand(
            Intent(app, GatewayService::class.java).apply { action = GatewayService.ACTION_STOP },
            0,
            1,
        )

        // The command thread is a plain thread, so the poll is a real wait;
        // the deadline is a ceiling, not a wait.
        val deadline = System.currentTimeMillis() + 10_000
        while (child.waited.get() == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        controller.destroy()

        val waited = child.waited.get()
        assertTrue(
            "stopGateway never waited on the child at all",
            waited != null,
        )
        val waitedMs = TimeUnit.MILLISECONDS.convert(waited!!.first, waited.second)
        assertTrue(
            "the exit wait was ${waitedMs}ms, under the 0.5s + 20s drain budget the gateway holds",
            waitedMs >= 20_500,
        )
    }
}