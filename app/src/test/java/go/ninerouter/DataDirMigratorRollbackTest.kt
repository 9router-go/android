package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import go.ninerouter.app.DataDirMigrator.Result
import go.ninerouter.app.DataDirMigrator.Written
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
 * What a failed migrate's rollback removes, and what it must never touch.
 *
 * The rollback is the dangerous half of the migrator: the copy already failed,
 * so the operator has one copy left and the code is now deleting things. This
 * suite pins the one rule that matters there - remove what this run created,
 * and nothing the destination owned before it started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataDirMigratorRollbackTest {

    private lateinit var root: File

    @Before
    fun setUp() {
        root = File(
            ApplicationProvider.getApplicationContext<Context>().cacheDir,
            "ddm-rollback-${System.nanoTime()}",
        ).apply { mkdirs() }
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    /** A source folder that looks like a gateway that has been used. */
    private fun installation(dir: File): File {
        File(dir, "db").mkdirs()
        File(dir, "db/data.sqlite").writeText("database")
        File(dir, "auth").mkdirs()
        File(dir, "auth/cli-secret").writeText("secret")
        File(dir, "machine-id").writeText("machine")
        return dir
    }

    /**
     * The bug: switching back to a folder that already holds an installation,
     * with the copy failing halfway, used to delete that installation.
     *
     * The failure is simulated the way it happens on a device - an `auth`
     * entry that cannot be written because a regular file already sits where
     * the directory belongs. Everything the migrator copied before that point
     * is what the rollback is allowed to remove; the database and the note
     * that were already there are not.
     */
    @Test
    fun `a failed move leaves the destination's own files alone`() {
        val from = installation(File(root, "src"))
        val to = File(root, "dst").apply { mkdirs() }
        // The destination's own installation, from before this run.
        File(to, "db").mkdirs()
        File(to, "db/keep.sqlite").writeText("keep")
        File(to, "notes.txt").writeText("mine")
        // Where the copy throws: a regular file where `auth` must be a dir.
        File(to, "auth").writeText("not a directory")

        val result = DataDirMigrator.migrate(from, to)

        assertTrue("expected a failure, got $result", result is Result.Failed)
        assertTrue(
            "the destination's own database was deleted by the rollback",
            File(to, "db/keep.sqlite").isFile,
        )
        assertTrue(
            "an unrelated file in the destination was deleted by the rollback",
            File(to, "notes.txt").isFile,
        )
    }

    /**
     * The rollback still has to do its job: a half-written installation is
     * what the old comment justified the deletion with, and leaving one behind
     * makes the next start open a database that is missing tables. Both
     * halves have to hold at once.
     */
    @Test
    fun `a failed move still removes what this run copied`() {
        val from = installation(File(root, "src"))
        val to = File(root, "dst").apply { mkdirs() }
        File(to, "auth").writeText("not a directory")

        DataDirMigrator.migrate(from, to)

        assertFalse(
            "the half-copied database was left in the destination",
            File(to, "db/data.sqlite").exists(),
        )
        assertFalse(
            "a copied credential file was left in the destination",
            File(to, "machine-id").exists(),
        )
    }

    /**
     * The destructive decision, on its own.
     *
     * A path the destination already had is not this run's to remove, even
     * though the copy wrote over it - deleting it would destroy the
     * destination's data rather than undo this run's work. The reverse order
     * matters too: a directory is only emptied once its children are gone, so
     * a child that was created alongside a directory that already existed is
     * still removed.
     */
    @Test
    fun `rollback targets exclude what the destination already had`() {
        val written = listOf(
            Written(File("/dst"), preexisting = false),
            Written(File("/dst/db"), preexisting = false),
            Written(File("/dst/db/data.sqlite"), preexisting = false),
            Written(File("/dst/db/keep.sqlite"), preexisting = true),
            Written(File("/dst/notes.txt"), preexisting = true),
        )

        val targets = DataDirMigrator.rollbackTargets(written)

        assertEquals(
            listOf("/dst/db/data.sqlite", "/dst/db", "/dst"),
            targets.map { it.path },
        )
    }

    /** A run that overwrote paths the destination already owned removes none of them. */
    @Test
    fun `a destination that already held every path gets no rollback targets`() {
        val written = listOf(
            Written(File("/dst/db"), preexisting = true),
            Written(File("/dst/db/data.sqlite"), preexisting = true),
        )

        assertTrue(
            "a pre-existing path must never be a rollback target: ${DataDirMigrator.rollbackTargets(written)}",
            DataDirMigrator.rollbackTargets(written).isEmpty(),
        )
    }
}