package go.ninerouter.app

import android.os.Looper
import androidx.fragment.app.FragmentActivity
import java.io.File
import java.io.IOException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * What happens to the gateway when the database work itself fails.
 *
 * runDatabaseIo stops the gateway, waits for the drain, runs the io and starts
 * it again — with no try/finally. A throw inside the io (the callers wrap
 * their own, but the copy is only half of the path) or a cancelled scope, which
 * is what a rotation during the drain produces, left the gateway stopped with
 * no message: the operator's next request failed until they noticed and pressed
 * Run themselves. The refusal path already showed the intended invariant — a
 * gateway that does not drain is started again before the bailed copy.
 *
 * The assertion is the restart intent, the same observable MergeIntoActive-
 * OrderTest reads its stop and start from.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DatabaseIoFailureRestartTest {

    private lateinit var root: File

    /** The live child the registry belief is borrowed from; destroyed in teardown. */
    private var child: Process? = null

    /** Whatever the failing io delivered to the thread, captured, never rethrown. */
    private var thrown: Throwable? = null
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    /**
     * A port nothing answers on.
     *
     * The drain wait probes the configured port to learn whether the gateway
     * is still holding the database open, and a port with nothing on it is the
     * drained case: the probe refuses at once and the drain settles without the
     * poll loop.
     */
    private val deadPort = "21999"

    @Before
    fun setUp() {
        root = File(
            RuntimeEnvironment.getApplication().cacheDir,
            "db-io-failure-${System.nanoTime()}",
        ).apply { mkdirs() }
        GatewayConfig(RuntimeEnvironment.getApplication()).port = deadPort
        // The io this suite makes throw leaves the coroutine with no handler,
        // and its uncaught delivery is not the question under test: the restart
        // is. Capture it and keep the run alive.
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, cause -> thrown = cause }
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        child?.destroyForcibly()
        InstanceRegistry.remove()
        root.deleteRecursively()
    }

    /** A live child process, recorded the way [GatewayService] records one. */
    private fun aRunningGateway() {
        child = ProcessBuilder("sleep", "30").start()
        InstanceRegistry.put(child!!, "127.0.0.1", 20130)
    }

    /** The actions [GatewayService] was asked to perform, in order. */
    private fun startedActions(): List<String> =
        shadowOf(RuntimeEnvironment.getApplication()).getAllStartedServices()
            .mapNotNull { it.action }

    private fun withSettings(body: (SettingsFragment) -> Unit) {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = SettingsFragment()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
        body(fragment)
        controller.pause().stop().destroy()
    }

    @Test
    fun `an io that throws still leaves the gateway started`() {
        aRunningGateway()

        withSettings { fragment ->
            val before = startedActions().size

            fragment.runDatabaseIoForTest { throw IOException("device went away") }
            // The launch runs on the main dispatcher; the paused looper has not
            // run it yet.
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(
                listOf(GatewayService.ACTION_STOP, GatewayService.ACTION_START),
                startedActions().drop(before),
            )
            // Teeth: a passing run means the io really did throw, not that the
            // launch never ran.
            assertTrue(
                "the io never threw, so this proved nothing: $thrown",
                thrown is IOException,
            )
        }
    }

    @Test
    fun `a gateway that was not running is not started by a failed io`() {
        withSettings { fragment ->
            val before = startedActions().size

            fragment.runDatabaseIoForTest { throw IOException("device went away") }
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(emptyList<String>(), startedActions().drop(before))
            assertTrue(
                "the io never threw, so this proved nothing: $thrown",
                thrown is IOException,
            )
        }
    }
}