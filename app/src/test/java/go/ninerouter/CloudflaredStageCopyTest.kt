package go.ninerouter.app

import android.content.Context
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The staged-copy decision in `GatewayLaunch.stageCloudflared`.
 *
 * The copy condition tested `target.lastModified() < source.lastModified()`,
 * but `File.copyTo` carries the source's mtime onto the staged copy, so the
 * comparison only re-copies while the source moves forward. A staged copy
 * whose mtime is newer than the source's - an extraction stamped with the APK
 * entry's timestamp rather than the install's - keeps old bytes that a `<`
 * test calls fresh. The mtime test is now `!=`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudflaredStageCopyTest {

    private fun context(): Context {
        val app = RuntimeEnvironment.getApplication()
        // The method reads the .so out of applicationInfo.nativeLibraryDir and
        // writes into filesDir; point the former at a directory this test owns.
        app.applicationInfo.nativeLibraryDir = createTempDir("nlib").absolutePath
        return app
    }

    private fun stage(app: Context): String? {
        val method = GatewayLaunch::class.java
            .getDeclaredMethod("stageCloudflared", Context::class.java)
            .apply { isAccessible = true }
        return method.invoke(GatewayLaunch, app) as String?
    }

    private fun source(app: Context): File =
        File(app.applicationInfo.nativeLibraryDir, "libcloudflared.so")

    private fun target(app: Context): File = File(app.filesDir, "bin/cloudflared")

    /** Writes a same-length source stamped at [mtime]. */
    private fun rewriteSourceSameLength(app: Context, bytes: String, mtime: Long) {
        val src = source(app)
        src.writeText(bytes)
        src.setLastModified(mtime)
    }

    @Test
    fun `an equal-length rebuild at a different mtime is re-copied`() {
        val app = context()
        val src = source(app)
        src.parentFile!!.mkdirs()
        // First install: one staged copy of the old bytes.
        src.writeText("AAAA")
        stage(app)
        val stagedMtime = target(app).lastModified()

        // Reinstall: same length, different bytes, stamped older than the
        // staged copy - the direction a `<` test calls "already fresh".
        rewriteSourceSameLength(app, "BBBB", stagedMtime - 60_000)
        stage(app)

        assertEquals("BBBB", target(app).readText())
    }

    @Test
    fun `an equal-length rebuild newer than the staged copy is re-copied`() {
        val app = context()
        val src = source(app)
        src.parentFile!!.mkdirs()
        src.writeText("AAAA")
        stage(app)
        val stagedMtime = target(app).lastModified()

        rewriteSourceSameLength(app, "BBBB", stagedMtime + 60_000)
        stage(app)

        assertEquals("BBBB", target(app).readText())
    }

    @Test
    fun `an unchanged binary is not re-copied and not re-chmodded`() {
        val app = context()
        val src = source(app)
        src.parentFile!!.mkdirs()
        src.writeText("AAAA")
        stage(app)
        val first = target(app)
        val stagedMtime = first.lastModified()
        // A chmod that lands inside the copy branch leaves this alone.
        first.setExecutable(false)

        stage(app)

        assertEquals(stagedMtime, target(app).lastModified())
        assertTrue("staged copy lost its exec bit", !target(app).canExecute())
    }
}