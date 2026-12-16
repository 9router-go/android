package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Which budget the database-export download runs on.
 *
 * `download` is the streaming path: it hands the caller the response's byte
 * stream so a database export - a whole SQLite file plus its WAL - lands on
 * disk straight from the socket. The writes that *produce* that export
 * already wait out `LONG_TIMEOUT_SECONDS` (`postLong`), but the download ran
 * on the shared 30s client with no way to ask for more, so a large database
 * died at half the budget its own writes had, and the operator read "the
 * gateway did not answer" about a gateway that was still streaming.
 *
 * The choice is a named constant rather than a literal at the call site or a
 * large-body loopback read that would have to run past 30s to fail: per
 * AGENTS.md §7 the decision (export download takes the long budget) is pure,
 * and only the effect - which OkHttp client the call runs on - needs a
 * device. This is that pin.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiClientDownloadTimeoutTest {

    @Test
    fun `the export download takes the long budget, not the default read budget`() {
        assertEquals(90L, downloadTimeoutSeconds())
        assertNotEquals(30L, downloadTimeoutSeconds())
    }
}