package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a staged copy whose chmod failed must not cost.
 *
 * [GatewayBinary.staged] used to answer the staged file on `isFile &&
 * length() > 0` alone, so a staged copy whose execute bit was missing —
 * an interrupted `atomicCopy`, a filesystem that refused the chmod — was
 * still the one [GatewayBinary.resolve] handed the start. The failure was
 * only discovered at `exec()`, where the EACCES fallback deleted the
 * staged copy ([GatewayService.startProcess] -> `GatewayBinaryStage.clear`)
 * and permanently lost an update that may have been fine, leaving the
 * operator on the bundled version with no record of why.
 *
 * What this pins: a staged file without the execute bit is treated as
 * absent — `staged()` answers null and `resolve()` returns the bundled
 * copy — while the file itself is left on disk for the next attempt to
 * diagnose, and a properly staged (executable) copy is still preferred.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StagedNotExecutableTest {

    private lateinit var app: Context
    private var originalLibDir: String? = null
    private lateinit var libDir: File

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        // resolve()'s fallback is the bundled copy, so the test needs one to
        // fall back TO: an executable lib9router.so in a stand-in
        // nativeLibraryDir, the way CloudflaredStageCopyTest stands one in.
        originalLibDir = app.applicationInfo.nativeLibraryDir
        libDir = File(app.cacheDir, "nlib-${System.nanoTime()}").apply { mkdirs() }
        app.applicationInfo.nativeLibraryDir = libDir.absolutePath
        File(libDir, "lib9router.so").apply {
            writeBytes(byteArrayOf(9, 9, 9))
            setExecutable(true, true)
        }
    }

    @After
    fun tearDown() {
        originalLibDir?.let { app.applicationInfo.nativeLibraryDir = it }
        libDir.deleteRecursively()
        GatewayBinary.stagedDir(app).deleteRecursively()
    }

    /** A downloaded archive the stage step copies from. */
    private fun downloaded(): File =
        File(app.cacheDir, "downloaded-${System.nanoTime()}.so")
            .apply { writeBytes(byteArrayOf(1, 2, 3)) }

    @Test
    fun `a staged copy without the execute bit is treated as absent`() {
        val staged = GatewayBinaryStage.stage(app, downloaded(), "1.9.19")
        assertTrue("the stage step must leave an executable copy", staged.canExecute())
        // The defect's own setup: the execute bit goes missing after staging.
        assertTrue(staged.setExecutable(false, false))

        assertNull(
            "a non-executable staged copy must not be handed to the start: ${GatewayBinary.staged(app)}",
            GatewayBinary.staged(app),
        )
        assertEquals(
            "resolve() must fall back to the bundled copy",
            File(libDir, "lib9router.so").absolutePath,
            GatewayBinary.resolve(app).absolutePath,
        )
        // The file is left for the next attempt to diagnose, not deleted:
        // deletion is the EACCES fallback's decision, made at exec time.
        assertTrue("the inert staged file must survive for diagnosis", staged.isFile)
    }

    @Test
    fun `a properly staged executable copy is still preferred`() {
        val staged = GatewayBinaryStage.stage(app, downloaded(), "1.9.19")
        assertEquals(staged.absolutePath, GatewayBinary.staged(app)?.absolutePath)
        assertEquals(staged.absolutePath, GatewayBinary.resolve(app).absolutePath)
    }
}