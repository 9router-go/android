package go.ninerouter.app

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The cases [execFallback] answers once the failure's cause is threaded into
 * it. The two-path decision (staged vs bundled) is covered by
 * [ExecFallbackTest]; what these pin is the second axis, which is the whole
 * defect: the retry deletes the attempted binary, so a retry on a failure that
 * had nothing to do with the device's policy destroys a verified download.
 */
class ExecFallbackCauseTest {

    private fun file(path: String) = File(path.replace('/', File.separatorChar))

    private val staged =
        file("/data/user/0/go.ninerouter.app/files/bin/lib9router.so")
    private val bundled =
        file("/data/app/~~abc/lib/arm64/lib9router.so")

    /** `error=13` is the documented shape: the SELinux-domain refusal. */
    @Test
    fun `error 13 is the permission refusal that retries`() {
        assertEquals(
            Fallback.RETRY_WITH_BUNDLED,
            execFallback(
                attempted = staged,
                bundled = bundled,
                cause = IOException("Cannot run program \"$staged\": error=13, Permission denied"),
            ),
        )
    }

    /** The message spelled as a bare symbol, and as the bare English. */
    @Test
    fun `the eacces spellings all retry`() {
        for (message in listOf(
            "error=13",
            "EACCES",
            "Permission denied",
            "eacces (permission denied) on exec of /data/user/0/go.ninerouter.app/files/bin",
        )) {
            assertEquals(
                "message: $message",
                Fallback.RETRY_WITH_BUNDLED,
                execFallback(staged, bundled, IOException(message)),
            )
        }
    }

    /**
     * The defect: a failure that is not about the device's policy at all. The
     * staged binary was fine; `exec()` failed for a reason that will not
     * repeat, and the retry's first act is to delete it.
     */
    @Test
    fun `a transient failure rethrows instead of deleting the staged binary`() {
        for (message in listOf(
            "error=2, No such file or directory",
            "error=26, Text file busy",
            "error=12, Cannot allocate memory",
            "error=5, I/O error",
            "Cannot run program \"$staged\": exec failed",
        )) {
            assertEquals(
                "message: $message",
                Fallback.RETHROW,
                execFallback(staged, bundled, IOException(message)),
            )
        }
    }

    /**
     * A message-less `IOException` says nothing about a policy refusal, so it
     * cannot be the one case that retries - and the retry's cost is deleting
     * the binary.
     */
    @Test
    fun `a cause with no message rethrows`() {
        assertEquals(Fallback.RETHROW, execFallback(staged, bundled, IOException()))
    }

    /**
     * The path rule still wins over the cause: the bundled binary failing is
     * rethrown even when the failure is the documented `EACCES`, because
     * retrying it runs the same bytes again.
     */
    @Test
    fun `the bundled path rethrows even for the documented refusal`() {
        assertEquals(
            Fallback.RETHROW,
            execFallback(
                attempted = bundled,
                bundled = bundled,
                cause = IOException("error=13, Permission denied"),
            ),
        )
    }

    /**
     * A caller with no cause keeps the pre-threading behaviour rather than
     * failing to compile: the parameter is defaulted, not required.
     */
    @Test
    fun `a caller with no cause keeps the old decision`() {
        assertEquals(Fallback.RETRY_WITH_BUNDLED, execFallback(staged, bundled))
    }
}