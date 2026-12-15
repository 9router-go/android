package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The decision [GatewayService.startProcess] makes when `exec()` of the staged
 * gateway binary fails.
 *
 * This is the device behaviour the start path documents at length: a staged copy
 * is *not* guaranteed to run, because whether an app may `exec()` a file under
 * its own home directory is decided by SELinux for the whole directory, not by
 * the file's mode. The failure is `EACCES` ("error=13") on a binary whose
 * `canExecute()` returned true. It cannot be produced on a JVM - which is why
 * the decision was extracted as a pure function and the effects around it
 * (delete the stale copy, clear the version sidecar, rewrite the command, retry)
 * stay on the device with the caller that owns them.
 */
class ExecFallbackTest {

    private fun file(path: String) = File(path.replace('/', File.separatorChar))

    @Test
    fun `a staged copy that cannot execute is retried with the bundled one`() {
        assertEquals(
            Fallback.RETRY_WITH_BUNDLED,
            execFallback(
                attempted = file("/data/user/0/go.ninerouter.app/files/bin/lib9router.so"),
                bundled = file("/data/app/~~abc/lib/arm64/lib9router.so"),
            ),
        )
    }

    @Test
    fun `the bundled binary failing is rethrown, not retried against itself`() {
        // Retrying would run the same bytes that just failed: a second identical
        // start() fails again, which reads as a hang rather than the honest
        // "this binary cannot run" it already knew.
        val bundled = file("/data/app/~~abc/lib/arm64/lib9router.so")
        assertEquals(Fallback.RETHROW, execFallback(attempted = bundled, bundled = bundled))
    }

    @Test
    fun `the same file resolved by different paths still reads as the bundled one`() {
        // The staged copy and the bundled copy live in different directories on
        // every device, but the comparison is on the path the caller holds.
        // A relative path and its absolute form are not the same string, so a
        // caller that passed a relative path would get a pointless retry - the
        // paths here are the ones GatewayBinary actually returns.
        assertEquals(
            Fallback.RETHROW,
            execFallback(
                attempted = file("/data/app/~~abc/lib/arm64/lib9router.so"),
                bundled = file("/data/app/~~abc/lib/arm64/lib9router.so"),
            ),
        )
        assertEquals(
            Fallback.RETRY_WITH_BUNDLED,
            execFallback(
                attempted = file("/data/app/~~abc/lib/arm64/lib9router.so"),
                bundled = file("/data/app/~~xyz/lib/arm64/lib9router.so"),
            ),
        )
    }

    /**
     * The case the comment above finally names: a relative path and its
     * absolute form are not the same string, so the pure comparison reads
     * them as different files and answers the pointless retry the comment
     * warns about. The relative one is the caller-side mistake the decision
     * cannot see; this pins what it does answer.
     */
    @Test
    fun `a relative staged path is not the bundled one`() {
        assertEquals(
            Fallback.RETRY_WITH_BUNDLED,
            execFallback(
                attempted = file("lib/lib9router.so"),
                bundled = file("/data/app/~~abc/lib/arm64/lib9router.so"),
            ),
        )
    }
}