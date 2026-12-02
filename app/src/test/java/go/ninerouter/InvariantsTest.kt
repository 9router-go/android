package go.ninerouter.app

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the rules that fail silently when they are broken.
 *
 * Each case here stands for a regression that shipped once and was found on a
 * device rather than in a test: an executable staged where Android refuses to
 * run it, a tunnel binary the gateway cannot locate, a credential leaving the
 * app inside an exported log, and a backup that would carry provider keys off
 * the phone. None of them is visible from a compile, and none of them is
 * noticed until the operator hits the exact path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InvariantsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /**
     * Since API 29 the app home is write-xor-execute, so a copy under
     * `filesDir/bin` cannot be started — the child dies with EACCES and there is
     * no fallback. `GatewayBinaryUpdater` staged one there and was removed;
     * this keeps it removed.
     */
    @Test
    fun `a staged copy under filesDir is never the executable`() {
        val staged = File(File(context.filesDir, "bin"), "lib9router.so")
        staged.parentFile?.mkdirs()
        staged.writeBytes(ByteArray(2048))
        staged.setExecutable(true)

        // Robolectric has no installer-extracted library, so resolve() is
        // expected to refuse rather than fall back. What must never happen is
        // that it answers with the staged file: that is the EACCES path.
        val outcome = runCatching { GatewayBinary.resolve(context) }

        outcome.getOrNull()?.let { resolved ->
            assertFalse(
                "resolve() returned the staged copy; Android cannot exec it",
                resolved.absolutePath == staged.absolutePath,
            )
            assertTrue(
                "resolve() must return the installer copy",
                resolved.absolutePath.startsWith(context.applicationInfo.nativeLibraryDir),
            )
            return
        }
        val message = outcome.exceptionOrNull()?.message.orEmpty()
        assertTrue(
            "resolve() must look in nativeLibraryDir, not filesDir/bin: $message",
            message.contains("nativeLibraryDir"),
        )
    }

    /**
     * The gateway looks for the bundled tunnel binary in `NATIVE_LIB_DIR` and
     * nowhere else on Android — the data dir is not exec-able and is not on
     * PATH. Dropping this variable turns every tunnel start into "cloudflared
     * not found".
     */
    @Test
    fun `the gateway environment points at the native library directory`() {
        val env = GatewayLaunch.env(context)

        assertEquals(
            context.applicationInfo.nativeLibraryDir,
            env["NATIVE_LIB_DIR"],
        )
    }

    /**
     * The data directory holds provider credentials. A backup would carry them
     * to whatever account the operator syncs with.
     */
    @Test
    fun `the app refuses cloud backup`() {
        val info = context.packageManager.getApplicationInfo(context.packageName, 0)
        assertFalse(
            "allowBackup must stay false; the data dir holds credentials",
            info.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0,
        )
    }

    /** A log is shared from the phone; a key in it is a key handed to a chat app. */
    @Test
    fun `an exported log carries no credential`() {
        val line = "GET /v1/chat?key=AIzaSyB1234567890abcdef&model=x HTTP/1.1 " +
            "Authorization: Bearer sk-abcdefghijklmnopqrstuvwxyz012345"
        val redacted = LogRedactor.redact(line)

        assertFalse(redacted.contains("AIzaSyB1234567890abcdef"))
        assertFalse(redacted.contains("sk-abcdefghijklmnopqrstuvwxyz012345"))
        assertTrue("the URL must survive so the report stays useful", redacted.contains("/v1/chat"))
        assertTrue("the param name must survive", redacted.contains("key="))
    }

    /** The resolution is a lookup, not a pin: a pinned value goes stale silently. */
    @Test
    fun `the build names the version it was given`() {
        // BuildConfig is generated from gateway-version.txt (or the
        // gradle.properties fallback). An empty value means neither was read.
        assertTrue(
            "GATEWAY_VERSION is empty; run scripts/fetch-gateway.sh",
            BuildConfig.GATEWAY_VERSION.isNotBlank(),
        )
    }
}
