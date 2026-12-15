package go.ninerouter.app

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The token-file generation a graceful stop depends on.
 *
 * `ensureTokenFiles` wrote with `writeText`, which truncates before it writes:
 * a process death or a full /data partition between the two leaves a
 * zero-length `auth/cli-secret`. The file exists, so the `!isFile` guard never
 * replaced it, and `GatewayStop` derives an empty token from empty bytes —
 * every stop then answers 401 before its request and `destroy()` SIGKILLs the
 * gateway forever.
 *
 * The write is now a temp file plus a rename with a read-back, and a file that
 * is present but no longer holds its hex is regenerated.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TokenFileRegenTest {

    /** Every unique directory this class made, deleted in [tearDown]. */
    private val made = mutableListOf<File>()

    private fun ensure(dataDir: File) {
        val service = GatewayService::class.java
            .getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance()
        GatewayService::class.java
            .getDeclaredMethod("ensureTokenFiles", File::class.java)
            .apply { isAccessible = true }
            .invoke(service, dataDir)
    }

    private fun secretText(dataDir: File) =
        File(dataDir, "auth/cli-secret").readText().trim()

    /**
     * A directory unique to this test method, under the app's own cache.
     *
     * It used to live in `java.io.tmpdir`. That made every run leave a
     * permanent tree behind (the name is unique per run by nanoTime, so
     * nothing ever overwrote one) and it made the class fail outright on a
     * host whose tmp is read-only, noexec or bounded - a phone-shaped device,
     * or a hardened CI runner, is exactly that.
     */
    private fun uniqueDir(tag: String): File =
        File(RuntimeEnvironment.getApplication().cacheDir, "tokens-$tag-${System.nanoTime()}")
            .apply { mkdirs() }
            .also { made += it }

    /**
     * The fixtures live under the app's own cache, not in the bare host temp
     * directory.
     *
     * Asserted rather than trusted: the trees are gone at the end of every run
     * only while the helper keeps pointing at the app's cache, and nothing else
     * in this class would notice it sliding back to the host tmpdir root - the
     * nanoTime suffix means no run ever overwrites another's, so nothing ever
     * fails. The cut is the tmpdir *root* and not the whole temp tree: the app
     * cache Robolectric hands out is itself rooted under java.io.tmpdir, and a
     * test like this one that ran on a phone-shaped host has to write where
     * that host's cacheDir points.
     */
    @Test
    fun `a fixture directory lives under the app cache, not the host tmpdir`() {
        val tmp = System.getProperty("java.io.tmpdir")
        val fixture = uniqueDir("where")
        assertTrue(
            "fixture was created outside the app cache: ${fixture.absolutePath}",
            fixture.absolutePath.startsWith(
                RuntimeEnvironment.getApplication().cacheDir.absolutePath,
            ),
        )
        assertFalse(
            "fixtures are being written straight into $tmp, where no run ever " +
                "overwrites one and nothing cleans them up",
            fixture.parentFile!!.absolutePath == java.io.File(tmp).absolutePath,
        )
    }

    @After
    fun tearDown() {
        made.forEach { it.deleteRecursively() }
        made.clear()
    }

    @Test
    fun `a zero-length secret is regenerated on the next ensure`() {
        val dataDir = uniqueDir("regen")
        File(dataDir, "machine-id").writeText("0123456789abcdef0123456789abcdef")
        File(dataDir, "auth").mkdirs()
        // The truncated-write aftermath: the file exists and holds nothing.
        File(dataDir, "auth/cli-secret").writeText("")
        assertEquals("", GatewayStop.deriveToken(dataDir))

        ensure(dataDir)

        val secret = secretText(dataDir)
        assertEquals(64, secret.length)
        assertTrue("secret is not hex: $secret", secret.all { it in '0'..'9' || it in 'a'..'f' })
        // A usable token: the derivation the stop path runs is non-empty.
        assertTrue(GatewayStop.deriveToken(dataDir).isNotEmpty())
    }

    @Test
    fun `a valid token pair is left alone`() {
        val dataDir = uniqueDir("valid")
        File(dataDir, "machine-id").writeText("0123456789abcdef0123456789abcdef")
        File(dataDir, "auth").mkdirs()
        File(dataDir, "auth/cli-secret").writeText("a1b2c3d4e5f60718293a4b5c6d7e8f90".repeat(2))
        val before = secretText(dataDir)

        ensure(dataDir)

        assertEquals(before, secretText(dataDir))
    }
}