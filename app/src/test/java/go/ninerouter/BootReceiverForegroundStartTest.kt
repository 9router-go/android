package go.ninerouter.app

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * A boot the platform refuses does not take the receiver's process down.
 *
 * [BootReceiver.onReceive] called [GatewayService.start] with no guard. On API
 * 31+ a foreground-service start from a boot broadcast the app does not qualify
 * for throws `ForegroundServiceStartNotAllowedException` - a BAL restriction,
 * or a BOOT_COMPLETED delivered late - and an uncaught throw in a receiver
 * crashes the process that hosts it. The operator's gateway is not started
 * either way; the crash is what turns that into a device that looks broken.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BootReceiverForegroundStartTest {

    private lateinit var filesDir: File

    @Before
    fun pointTheLogAtATempFile() {
        filesDir = File(RuntimeEnvironment.getApplication().cacheDir, "bootlog-${System.nanoTime()}")
            .apply { mkdirs() }
        AppLog.install(filesDir)
    }

    @After
    fun tearDown() {
        filesDir.deleteRecursively()
    }

    @Test
    fun `a boot the platform refuses does not crash the receiver`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        GatewayConfig(app).startOnBoot = true

        // The refusal the platform makes for a foreground service it will not
        // let this broadcast start, which is an IllegalStateException subclass.
        val refused = android.app.ForegroundServiceStartNotAllowedException(
            "startForegroundService() not allowed due to BAL restriction",
        )
        val intent = Intent(app, BootReceiver::class.java).apply {
            action = Intent.ACTION_BOOT_COMPLETED
        }

        // No throw out of onReceive: the assertion is the call itself.
        BootReceiver().onReceive(refusingContext(refused), intent)

        val log = runCatching { AppLog.logFile(filesDir).readText() }.getOrDefault("")
        assertTrue(
            "the refusal must be written under BootReceiver's own tag, not swallowed: $log",
            log.contains("[BootReceiver] boot start not delivered"),
        )
    }

    /** A context whose foreground-service starts throw, the way the platform's do. */
    private fun refusingContext(cause: Throwable): Context {
        val app = ApplicationProvider.getApplicationContext<Context>()
        return object : ContextWrapper(app) {
            override fun startForegroundService(service: Intent?): android.content.ComponentName? {
                throw cause
            }
        }
    }
}