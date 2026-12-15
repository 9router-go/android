package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import go.ninerouter.app.DataDirMigrator.Result
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * copyTree and wouldMove: the recursive copy that moves a live installation,
 * and the UI's preview of it.
 *
 * copyTree is the copy `migrate` runs a move through - the recursive walk
 * that also records which paths were newly written, because a failed move's
 * rollback deletes exactly those and nothing the destination owned before.
 * A rollback that reaches a pre-existing file is data loss, and a copy that
 * quietly skips files is an incomplete installation the caller then deletes
 * the source of. Both halves are pinned here on a destination that already
 * holds something, which is the only shape that tells the two apart.
 *
 * Robolectric supplies the logging the failure path calls into.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataDirMigratorCopyTreeTest {

    private lateinit var context: Context
    private lateinit var root: File

    /** A source directory that looks like a gateway that has been used. */
    private fun installation(dir: File): File {
        File(dir, "db").mkdirs()
        File(dir, "db/data.sqlite").writeText("database")
        File(dir, "db/data.sqlite-wal").writeText("wal")
        File(dir, "db/data.sqlite-shm").writeText("shm")
        File(dir, "auth").mkdirs()
        File(dir, "auth/cli-secret").writeText("secret")
        File(dir, "machine-id").writeText("machine")
        return dir
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        root = File(context.cacheDir, "ddm-copy-${System.nanoTime()}")
        root.mkdirs()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `a copy into a destination that already holds a file adds the source files beside it`() {
        val from = installation(File(root, "src"))
        val to = File(root, "dst").apply { mkdirs() }
        // One file the destination owned before this run.
        File(to, "notes.txt").writeText("mine")

        assertEquals(Result.Moved, DataDirMigrator.migrate(from, to))

        // The copy adds to the destination; it does not replace the folder
        // and it does not drop into it partially.
        assertEquals("mine", File(to, "notes.txt").readText())
        assertEquals("database", File(to, "db/data.sqlite").readText())
        assertEquals("wal", File(to, "db/data.sqlite-wal").readText())
        assertEquals("shm", File(to, "db/data.sqlite-shm").readText())
        assertEquals("secret", File(to, "auth/cli-secret").readText())
        assertEquals("machine", File(to, "machine-id").readText())
    }

    @Test
    fun `a rollback after a partial copy removes only the added files`() {
        val from = installation(File(root, "src"))
        val to = File(root, "dst").apply { mkdirs() }
        // The destination's own file, sitting where the source's `auth`
        // directory has to be written. The copy gets as far as `db` and
        // `machine-id` before it fails on it.
        File(to, "auth").writeText("their own")

        val result = DataDirMigrator.migrate(from, to)

        assertTrue("expected a failure, got $result", result is Result.Failed)
        // Every path this run created is removed - the half-copied
        // installation must not be left for the next start to open.
        assertFalse(
            "a copied database was left in the destination",
            File(to, "db/data.sqlite").exists(),
        )
        assertFalse(
            "a copied sidecar was left in the destination",
            File(to, "db/data.sqlite-wal").exists(),
        )
        assertFalse(
            "a copied credential was left in the destination",
            File(to, "machine-id").exists(),
        )
        // And nothing the destination owned before the run goes with them,
        // even though the copy wrote over the same path.
        assertEquals("their own", File(to, "auth").readText())
        // The source is the operator's data; the failed move never consumed it.
        assertEquals("database", File(from, "db/data.sqlite").readText())
        assertEquals("wal", File(from, "db/data.sqlite-wal").readText())
        assertEquals("secret", File(from, "auth/cli-secret").readText())
    }

    @Test
    fun `wouldMove is true only when the source holds a database directory`() {
        val used = installation(File(root, "src"))
        val unused = File(root, "empty").apply { mkdirs() }

        assertTrue(
            "a source with a db directory would move",
            DataDirMigrator.wouldMove(context, used, File(root, "dst")),
        )
        assertFalse(
            "a folder that was never used would not move",
            DataDirMigrator.wouldMove(context, unused, File(root, "dst")),
        )
        // A switch to the same folder is not a move, whatever it holds.
        assertFalse(
            "the same folder is not a move",
            DataDirMigrator.wouldMove(context, used, used),
        )
    }
}