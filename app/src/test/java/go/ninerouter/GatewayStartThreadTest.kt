package go.ninerouter.app

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * The start's heavy work runs off the main looper.
 *
 * `onStartCommand` used to run [GatewayService.startGateway] itself, and the
 * body calls `GatewayLaunch.env` — which stages a 25 MB cloudflared, writes
 * the token files and stats the binary before `ProcessBuilder.start()` — so
 * the Run button and the notification's start action blocked the UI thread
 * for the whole duration. The start is routed through the service's command
 * path now; this pins it with the env seam in place, so a future direct call
 * on the main thread fails here.
 *
 * A replaced [GatewayLaunch.staging] records where `env()` ran: the thread
 * the production code would have spent its 25 MB on. A resolvable staged
 * binary puts the start deep enough to reach `env()`, and the exec that
 * follows fails into the service's own `fail()` path, which is not this
 * test's subject.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayStartThreadTest {

    private lateinit var controller: ServiceController<GatewayService>
    private lateinit var stagedBinary: File
    private val recordedLooper = AtomicReference<Looper>()
    private lateinit var envRan: CountDownLatch

    @Before
    fun stageAResolvableBinary() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        // The copy GatewayBinary prefers: the start then reaches env() and
        // fails later, at exec, where this scenario ends.
        stagedBinary = File(GatewayBinary.stagedDir(app), "lib9router.so").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
            setExecutable(true, true)
        }
        controller = Robolectric.buildService(GatewayService::class.java).create()
    }

    @After
    fun tearDown() {
        stagedBinary.delete()
        controller.destroy()
    }

    @Test
    fun `the start's env runs off the main looper`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val originalStaging = GatewayLaunch.staging
        envRan = CountDownLatch(1)
        recordedLooper.set(null)
        GatewayLaunch.staging = { context ->
            recordedLooper.set(Looper.myLooper())
            envRan.countDown()
            File(context.cacheDir, "cloudflared-bin").apply { mkdirs() }.absolutePath
        }
        try {
            // The action the Run button and the notification send: whatever
            // onStartCommand dispatches, env() must run off the main looper.
            controller.get().onStartCommand(
                Intent(app, GatewayService::class.java),
                0,
                1,
            )
            assertTrue("env() never ran", envRan.await(10, TimeUnit.SECONDS))
        } finally {
            GatewayLaunch.staging = originalStaging
        }

        // The defect's own reading: a start on the caller's stack records the
        // main looper. A worker thread's own looper, or none at all, passes.
        assertNotSame(
            "env() ran on the main looper",
            Looper.getMainLooper(),
            recordedLooper.get(),
        )
    }
}