package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The ordering the Settings screen wraps a database export or restore in.
 *
 * This is the precondition [DataDirBackup] documents and its callers ignored: a
 * running gateway holds `data.sqlite` open and writes the WAL while the copy
 * runs, so an archive taken over a live gateway opens and is corrupt, and a
 * restore swapped under a live gateway is overwritten by the process still
 * writing. Both failure modes are silent - the operation "succeeds" and the
 * damage only shows up later.
 *
 * The effects (stopping the service, waiting for the drain, starting it again)
 * need a device; the order they run in does not, which is why it lives here as
 * a pure step list (AGENTS.md §7). Deleting the STOP branch is what breaks a
 * running gateway's export or restore, and both tests below fail without it.
 */
class DatabaseIoStepsTest {

    @Test
    fun `a running gateway is stopped before the copy and started again after`() {
        assertEquals(
            listOf(DatabaseIoStep.STOP, DatabaseIoStep.IO, DatabaseIoStep.START),
            databaseIoSteps(wasRunning = true),
        )
    }

    @Test
    fun `a stopped gateway gets plain IO with neither a stop nor a start`() {
        assertEquals(
            listOf(DatabaseIoStep.IO),
            databaseIoSteps(wasRunning = false),
        )
    }
}