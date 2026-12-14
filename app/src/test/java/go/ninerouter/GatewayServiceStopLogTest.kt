package go.ninerouter.app

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * A stop the platform refuses is logged, not swallowed.
 *
 * [GatewayService.stop] caught the `IllegalStateException` of a refused
 * `startService` and did nothing with it. The platform refuses that start from
 * the background on API 26+ exactly the way it refuses a start for a service
 * that is already gone, so the stop is dropped, the gateway keeps running, and
 * the UI reports it stopped - with no line anywhere naming the cause.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayServiceStopLogTest {

    private lateinit var filesDir: File

    @Before
    fun pointTheLogAtATempFile() {
        filesDir = File(System.getProperty("java.io.tmpdir"), "gwstoplog-${System.nanoTime()}")
            .apply { mkdirs() }
        AppLog.install(filesDir)
    }

    @Test
    fun `a refused startService leaves a log line naming the tag`() {
        val context = refusingContext {
            throw IllegalStateException(
                "Not allowed to start service Intent { go.ninerouter.app/.GatewayService }: " +
                    "app is in background",
            )
        }

        GatewayService.stop(context)

        // Read as empty when the write never happened: the swallow the fix
        // removes leaves no file at all.
        val log = runCatching { AppLog.logFile(filesDir).readText() }.getOrDefault("")
        assertTrue(
            "the refusal must be written under GatewayService's own tag, not dropped: $log",
            log.contains("[GatewayService] stop not delivered"),
        )
    }

    /** A context whose service starts throw, the way the platform's do. */
    private fun refusingContext(thrower: () -> Unit): Context {
        val app = ApplicationProvider.getApplicationContext<Context>()
        return object : ContextWrapper(app) {
            override fun startService(service: Intent?): android.content.ComponentName? {
                thrower()
                error("unreachable")
            }
        }
    }
}