package go.ninerouter.app

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * What a start does when the APK cannot supply an executable gateway.
 *
 * [GatewayBinary.bundled] throws IllegalStateException when the native
 * library is missing from `nativeLibraryDir` or not executable — both a
 * malformed APK. That throw escaped onStartCommand, and onStartCommand has
 * already posted the foreground notification: the service died mid-start
 * with a notification up and nothing that explains why.
 *
 * The whole start body is inside the try now, and its catch is Exception
 * rather than IOException, so the defect reaches [GatewayService]'s `fail()`
 * — the service's own vocabulary: log it, clear the registry and stop the
 * service on its own terms. This drives the start the way the framework
 * does, with an empty nativeLibraryDir, and asserts the service survived its
 * own failure and explained it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayStartFailureTest {

    private lateinit var controller: ServiceController<GatewayService>

    /** The real nativeLibraryDir, restored after the malformed-APK setup. */
    private var originalLibDir: String? = null

    @Before
    fun pointNativeLibraryDirAtAnEmptyDirectory() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        originalLibDir = app.applicationInfo.nativeLibraryDir
        val empty = File(app.cacheDir, "empty-nativeLibraryDir").apply { mkdirs() }
        app.applicationInfo.nativeLibraryDir = empty.absolutePath
        controller = Robolectric.buildService(GatewayService::class.java).create()
    }

    @After
    fun restoreNativeLibraryDir() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        originalLibDir?.let { app.applicationInfo.nativeLibraryDir = it }
    }

    /**
     * Waits, bounded, for the command path to stop the service after the
     * failed start. The start runs on a worker thread now, so the effects
     * arrive asynchronously; a bounded wait keeps the assertion about the
     * behaviour (the service stops itself and explains why) rather than
     * about the timing.
     */
    private fun awaitStopBySelf() {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (shadowOf(controller.get()).isStoppedBySelf) return
            Thread.sleep(20)
        }
    }

    @Test
    fun `a missing bundled library fails the start instead of killing the service`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(app, GatewayService::class.java).apply {
            action = GatewayService.ACTION_START
        }

        // The defect's whole shape: the exception this used to throw out of.
        controller.get().onStartCommand(intent, 0, 1)

        // A START now runs on the service's command path, which is a worker
        // thread - that is the point of the path - so the stop this asserts
        // is no longer synchronous with onStartCommand's return. The
        // contract that changed is *when* the failed start stops the service,
        // not *that* it does; both assertions below are unchanged and are
        // waited for rather than relaxed.
        awaitStopBySelf()

        assertTrue(
            "the service did not stop itself after the failed start",
            shadowOf(controller.get()).isStoppedBySelf,
        )
        // fail() is the path that logs the reason: without it the operator
        // gets a notification that says nothing about a gateway that is down.
        val log = AppLog.logFile(app.filesDir).takeIf { it.isFile }?.readText().orEmpty()
        assertTrue(
            "the failed start was not explained in app.log",
            log.contains("gateway library missing from nativeLibraryDir"),
        )
    }
}