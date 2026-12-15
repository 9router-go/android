package go.ninerouter.app

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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
        filesDir = File(RuntimeEnvironment.getApplication().cacheDir, "gwstoplog-${System.nanoTime()}")
            .apply { mkdirs() }
        AppLog.install(filesDir)
    }

    @After
    fun tearDown() {
        filesDir.deleteRecursively()
    }

    /**
     * The fixture lives under the app's own cache, not in the bare host temp
     * directory.
     *
     * Asserted rather than trusted: the trees are gone at the end of every run
     * only while [pointTheLogAtATempFile] keeps pointing at the app's cache,
     * and nothing else in this class would notice it sliding back to the host
     * tmpdir root - the nanoTime suffix means no run ever overwrites another's,
     * so nothing ever fails. The cut is the tmpdir *root* and not the whole
     * temp tree: the app cache Robolectric hands out is itself rooted under
     * java.io.tmpdir.
     */
    @Test
    fun `the log fixture lives under the app cache, not the host tmpdir`() {
        val tmp = System.getProperty("java.io.tmpdir")
        assertTrue(
            "fixture was created outside the app cache: ${filesDir.absolutePath}",
            filesDir.absolutePath.startsWith(
                RuntimeEnvironment.getApplication().cacheDir.absolutePath,
            ),
        )
        assertFalse(
            "fixtures are being written straight into $tmp, where no run ever " +
                "overwrites one and nothing cleans them up",
            filesDir.parentFile!!.absolutePath == java.io.File(tmp).absolutePath,
        )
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