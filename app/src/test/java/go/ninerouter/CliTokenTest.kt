package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Covers the derivation of the gateway's CLI token.
 *
 * This is the credential every native screen authenticates with, so the one
 * thing that must never happen is a formula that agrees with itself and with
 * nobody else: a wrong salt, a different concatenation order or a missing
 * truncation each produce a token that is a perfectly good SHA-256 of the wrong
 * bytes, and the symptom is a 401 on every native screen while the WebView
 * dashboard beside it works - which reads as "the app is not logged in" rather
 * than "the app derived a different number".
 *
 * The expected values below are computed by the gateway's own Go code
 * (`internal/auth/clitoken.go`: `sha256(machineId + "9r-cli-auth" +
 * cliSecret).hex[:16]`), not by this implementation, so the test fails when the
 * two drift apart rather than when this file changes.
 */
class CliTokenTest {
    /**
     * Pins the full formula against a vector produced by the Go side.
     *
     * `machineId` and `cliSecret` are the exact strings the gateway writes into
     * those two files (lowercase hex), and the expected token is what
     * `sha256(machineId + salt + secret).hex[:16]` returns for them.
     */
    @Test
    fun `derives the gateway token from machine id and cli secret`() {
        val machineId = "0123456789abcdef"
        val cliSecret = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
        assertEquals(
            "9f0c1508f12f88f9",
            CliTokenDerive.tokenFrom(machineId, cliSecret),
        )
    }

    /**
     * A second vector, so the first cannot pass by collision.
     *
     * Also the case that matters for the real files: both inputs are 16 and 32
     * bytes of hex respectively, which is what [GatewayService.ensureTokenFiles]
     * writes, so the length the gateway derives from is the length pinned here.
     */
    @Test
    fun `derives a different token for different inputs`() {
        val machineId = "a1b2c3d4e5f60718"
        val cliSecret = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
        assertEquals(
            "22a04292dc68c9da",
            CliTokenDerive.tokenFrom(machineId, cliSecret),
        )
        assertNotEquals(
            CliTokenDerive.tokenFrom("a1b2c3d4e5f60718", cliSecret),
            CliTokenDerive.tokenFrom("0000000000000000", cliSecret),
        )
    }

    /** 16 characters, not 64: the gateway truncates before comparing. */
    @Test
    fun `truncates to the length the gateway compares`() {
        val token = CliTokenDerive.tokenFrom("0123456789abcdef", "ff")
        assertEquals(16, token.length)
    }

    /**
     * Missing files must produce no credential, not a wrong one.
     *
     * The gateway has not finished booting when this happens: it generates
     * `machine-id` and `auth/cli-secret` on first use, so a call made in that
     * window sees one or both absent. Deriving anyway - hashing a half-empty
     * string - would send a token that can never match, and the screen would
     * report "unauthorized" about a gateway that is merely still starting.
     */
    @Test
    fun `returns empty when either file is missing`() {
        assertEquals("", CliTokenDerive.tokenFrom("", "ff"))
        assertEquals("", CliTokenDerive.tokenFrom("ff", ""))
        assertEquals("", CliTokenDerive.tokenFrom("", ""))
    }

    /** Hex output, because the gateway compares hex characters. */
    @Test
    fun `produces lowercase hex`() {
        val token = CliTokenDerive.tokenFrom("0123456789abcdef", "ff")
        assertTrue("token was $token", token.all { it in '0'..'9' || it in 'a'..'f' })
    }

    /**
     * The memoization key must be inert when nothing moved: it is computed on
     * every request, before the cache is consulted, so a key that drifted on
     * its own would re-derive every call and quietly undo the whole point.
     */
    @Test
    fun `cache key is stable when nothing moves`() {
        val dir = File("/data/user/0/go.ninerouter.app/files/data")
        assertEquals(
            cliTokenCacheKey(dir, longArrayOf(1_700_000_000_000L, 1_700_000_000_500L)),
            cliTokenCacheKey(dir, longArrayOf(1_700_000_000_000L, 1_700_000_000_500L)),
        )
    }

    /**
     * A rotated secret must invalidate the cache. Both files carry the
     * generation, so moving either one has to move the key - a key that
     * ignored `cli-secret` would serve the pre-rotation token and answer 401
     * on every native screen.
     */
    @Test
    fun `cache key changes when either token file moves`() {
        val dir = File("/data/user/0/go.ninerouter.app/files/data")
        val base = cliTokenCacheKey(dir, longArrayOf(1_700_000_000_000L, 1_700_000_000_500L))
        assertNotEquals(
            base,
            cliTokenCacheKey(dir, longArrayOf(1_700_000_001_000L, 1_700_000_000_500L)),
        )
        assertNotEquals(
            base,
            cliTokenCacheKey(dir, longArrayOf(1_700_000_000_000L, 1_700_000_001_500L)),
        )
    }

    /**
     * The two mtimes are order-sensitive: machine-id first, then cli-secret.
     * A key that could not tell them apart would treat a swapped pair as the
     * same generation.
     */
    @Test
    fun `cache key tells the two token files apart`() {
        val dir = File("/data/user/0/go.ninerouter.app/files/data")
        assertNotEquals(
            cliTokenCacheKey(dir, longArrayOf(1_700_000_000_000L, 1_700_000_000_500L)),
            cliTokenCacheKey(dir, longArrayOf(1_700_000_000_500L, 1_700_000_000_000L)),
        )
    }

    /**
     * A changed data dir is the other invalidation: a second gateway instance
     * derives a different token, so its directory must not share an entry
     * with the primary's.
     */
    @Test
    fun `cache key changes when the data dir changes`() {
        assertNotEquals(
            cliTokenCacheKey(File("/data/dir-one"), longArrayOf(1_700_000_000_000L, 1_700_000_000_500L)),
            cliTokenCacheKey(File("/data/dir-two"), longArrayOf(1_700_000_000_000L, 1_700_000_000_500L)),
        )
    }
/**
 * The graceful stop derives its credential through the same function as every
 * native screen.
 *
 * GatewayStop used to carry its own copy of the formula — same salt, same
 * truncation, uncached, and through the platform's default charset where the
 * shared one pins UTF-8. The failure that copy risks is not a test failure:
 * the native screens keep working through [CliTokenDerive] while the stop
 * answers 401 and the caller falls back to `destroy()`, the SIGKILL cut of a
 * SQLite write. This test pins the stop path to the gateway's vector directly,
 * so a drift here cannot hide behind a copy that is only ever pinned against
 * itself.
 */
@Test
fun `the graceful stop derives the gateway token`() {
    val dataDir = java.nio.file.Files.createTempDirectory("gateway-stop").toFile()
    File(dataDir, "auth").mkdirs()
    File(dataDir, "machine-id").writeText("0123456789abcdef")
    File(dataDir, "auth/cli-secret")
        .writeText("fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")

    assertEquals("9f0c1508f12f88f9", GatewayStop.deriveToken(dataDir))
}

/**
 * An absent file derives nothing. The gateway writes both files on its first
 * boot, and a stop requested before that must not present a token the gateway
 * would refuse — an empty one sends request() to the destroy() fallback, which
 * is the honest path for a gateway that never finished booting.
 */
@Test
fun `an incomplete credential derives no token`() {
    val dataDir = java.nio.file.Files.createTempDirectory("gateway-stop").toFile()
    File(dataDir, "auth").mkdirs()
    File(dataDir, "machine-id").writeText("0123456789abcdef")
    assertEquals("", GatewayStop.deriveToken(dataDir))

    val both = java.nio.file.Files.createTempDirectory("gateway-stop").toFile()
    assertEquals("", GatewayStop.deriveToken(both))
}
}
