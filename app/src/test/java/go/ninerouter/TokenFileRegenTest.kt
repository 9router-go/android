package go.ninerouter.app

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
class TokenFileRegenTest {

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

    @Test
    fun `a zero-length secret is regenerated on the next ensure`() {
        val dataDir = Files.createTempDirectory("tokens").toFile()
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
        val dataDir = Files.createTempDirectory("tokens").toFile()
        File(dataDir, "machine-id").writeText("0123456789abcdef0123456789abcdef")
        File(dataDir, "auth").mkdirs()
        File(dataDir, "auth/cli-secret").writeText("a1b2c3d4e5f60718293a4b5c6d7e8f90".repeat(2))
        val before = secretText(dataDir)

        ensure(dataDir)

        assertEquals(before, secretText(dataDir))
    }
}