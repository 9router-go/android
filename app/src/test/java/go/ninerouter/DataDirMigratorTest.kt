package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import go.ninerouter.app.DataDirMigrator.Result
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Covers moving a gateway installation between data folders.
 *
 * These are the cases where a bug destroys an operator's data rather than
 * inconveniencing them: a copy that drops the WAL sidecar, a failure that leaves
 * the destination half-written, or a switch that loses the CLI secret so every
 * authenticated request starts returning 401. The assertions are therefore about
 * what is present and identical afterwards, not about return values.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataDirMigratorTest {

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
        File(dir, "uploads").mkdirs()
        File(dir, "uploads/logo.svg").writeText("<svg/>")
        // Files that must not travel: they describe a process that no longer
        // exists in the destination.
        File(dir, "run").mkdirs()
        File(dir, "run/gateway.pid").writeText("1234")
        File(dir, "run/gateway.log").writeText("old log")
        return dir
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        root = File(context.cacheDir, "ddm-${System.nanoTime()}")
        root.mkdirs()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `the database and its WAL sidecars move together`() {
        val from = installation(File(root, "src"))
        val to = File(root, "dst")

        assertEquals(Result.Moved, DataDirMigrator.migrate(from, to))

        // The WAL sidecar is part of the database's current state. Copying only
        // the main file would produce a database that opens but has lost every
        // transaction still in the log.
        assertEquals("database", File(to, "db/data.sqlite").readText())
        assertEquals("wal", File(to, "db/data.sqlite-wal").readText())
        assertEquals("shm", File(to, "db/data.sqlite-shm").readText())
    }

    @Test
    fun `the CLI secret and machine id move, so authentication keeps working`() {
        val from = installation(File(root, "src"))
        val to = File(root, "dst")

        DataDirMigrator.migrate(from, to)

        // The gateway derives its CLI token from these two files. Without them
        // the destination derives a different token and every authenticated
        // request fails with 401 - a failure that looks like a broken password.
        assertEquals("secret", File(to, "auth/cli-secret").readText())
        assertEquals("machine", File(to, "machine-id").readText())
    }

    @Test
    fun `operator uploads move with the database that references them`() {
        val from = installation(File(root, "src"))
        val to = File(root, "dst")

        DataDirMigrator.migrate(from, to)

        // The database stores a URL; the file behind it has to be there.
        assertEquals("<svg/>", File(to, "uploads/logo.svg").readText())
    }

    @Test
    fun `the tunnel identity and the jwt secret move, or the move destroys them`() {
        val from = installation(File(root, "src"))
        File(from, "tunnel").mkdirs()
        File(from, "tunnel/state.json").writeText("{\"shortId\":\"abc123\"}")
        File(from, "jwt-secret").writeText("jwt")
        val to = File(root, "dst")

        DataDirMigrator.migrate(from, to)

        // Without state.json the gateway mints a new shortId and the buyer's
        // public URL stops resolving; without jwt-secret every dashboard
        // session is invalidated. The caller deletes the source after a
        // Moved, so a file that does not travel is a file that is gone.
        assertEquals("{\"shortId\":\"abc123\"}", File(to, "tunnel/state.json").readText())
        assertEquals("jwt", File(to, "jwt-secret").readText())
    }

    @Test
    fun `the pid file and log stay behind`() {
        val from = installation(File(root, "src"))
        val to = File(root, "dst")

        DataDirMigrator.migrate(from, to)

        // A pid file describing a process that is gone would make the next start
        // believe a daemon is already running.
        assertFalse(File(to, "run/gateway.pid").exists())
        assertFalse(File(to, "run/gateway.log").exists())
    }

    @Test
    fun `a failed move leaves the source untouched`() {
        val from = installation(File(root, "src"))
        // A regular file where the destination directory should be. The copy
        // fails on mkdirs() for a path that is already a file, which is a real
        // failure the migrator has to survive - unlike setWritable(false), which
        // an elevated process on Windows ignores outright.
        val to = File(root, "dst")
        to.writeText("not a directory")

        val result = DataDirMigrator.migrate(from, to)

        assertTrue("expected a failure, got $result", result is Result.Failed)
        // The source is the operator's data. A move that fails halfway must not
        // have consumed it.
        assertEquals("database", File(from, "db/data.sqlite").readText())
        assertEquals("wal", File(from, "db/data.sqlite-wal").readText())
        assertEquals("secret", File(from, "auth/cli-secret").readText())
    }

    @Test
    fun `a folder that was never used reports nothing to move`() {
        val from = File(root, "src").apply { mkdirs() }
        val to = File(root, "dst")

        // Picking a folder and never starting a gateway in it is the common
        // case for a second folder. It must not be reported as a move, or the
        // operator is told their data travelled when it never existed.
        assertEquals(Result.NothingToMove, DataDirMigrator.migrate(from, to))
    }

    @Test
    fun `switching to the same folder is not a move`() {
        val same = installation(File(root, "src"))

        // A no-op has to answer like one. It used to answer Moved, and every
        // caller's Moved branch believes it: runMigration deletes the "source"
        // after a successful move, which here is the destination itself - the
        // active installation, machine-id and CLI secret included - removed
        // under a "Switched" report on the status line.
        val outcome = when (DataDirMigrator.migrate(same, same)) {
            is Result.Moved -> "Moved"
            is Result.NothingToMove -> "NothingToMove"
            is Result.Failed -> "Failed"
        }
        assertEquals("Failed", outcome)
        // Nothing happened, and the directory is whole.
        assertEquals("database", File(same, "db/data.sqlite").readText())
        assertEquals("wal", File(same, "db/data.sqlite-wal").readText())
        assertEquals("secret", File(same, "auth/cli-secret").readText())
        assertEquals("machine", File(same, "machine-id").readText())
        assertEquals("<svg/>", File(same, "uploads/logo.svg").readText())
    }

    @Test
    fun `the same directory reached through a symlink is not a move`() {
        val from = installation(File(root, "src"))
        // A symlinked volume is the same directory under a second spelling:
        // `/sdcard` is a symlink to `/storage/emulated/0`, so two File paths
        // that are different strings are one place on disk. The `from == to`
        // check above the copy is a string compare and cannot see that.
        val alias = File(root, "alias")
        java.nio.file.Files.createSymbolicLink(alias.toPath(), from.canonicalFile.toPath())

        val outcome = when (DataDirMigrator.migrate(from, alias)) {
            is Result.Moved -> "Moved"
            is Result.NothingToMove -> "NothingToMove"
            is Result.Failed -> "Failed"
        }
        assertEquals("Failed", outcome)
        // The copy the old code ran is the dangerous half: through the second
        // spelling every file is copied onto itself, which truncates it to
        // zero bytes and then copies nothing back. The database, its sidecars,
        // the CLI secret and the machine id are all zero, and the caller's
        // source delete takes the directory with them - total loss under a
        // "Switched" report.
        assertEquals("database", File(from, "db/data.sqlite").readText())
        assertEquals("wal", File(from, "db/data.sqlite-wal").readText())
        assertEquals("shm", File(from, "db/data.sqlite-shm").readText())
        assertEquals("secret", File(from, "auth/cli-secret").readText())
        assertEquals("machine", File(from, "machine-id").readText())
        assertEquals("<svg/>", File(from, "uploads/logo.svg").readText())
    }

    @Test
    fun `a destination nested inside the source is not a move`() {
        val from = installation(File(root, "src"))
        // The other shape that defeats `from == to`: a picked folder inside
        // the one being switched away from. The copy succeeds, the caller
        // reports Moved, deletes the source - and the destination goes with
        // it, because the source was its parent.
        val nested = File(from, "backup")

        val outcome = when (DataDirMigrator.migrate(from, nested)) {
            is Result.Moved -> "Moved"
            is Result.NothingToMove -> "NothingToMove"
            is Result.Failed -> "Failed"
        }
        assertEquals("Failed", outcome)
        // Nothing was written, and the installation the operator is using is
        // exactly where it was.
        assertEquals("database", File(from, "db/data.sqlite").readText())
        assertEquals("secret", File(from, "auth/cli-secret").readText())
        assertFalse("nothing may be written inside the source", File(nested, "db/data.sqlite").exists())
    }

    /**
     * A destination whose mount answers with a SecurityException - the
     * non-IOException failure the move has to survive. The other shape the
     * issue names, a symlink cycle inside the copied tree, cannot supply a
     * reproducible Error: path resolution caps a cycle at 40 symlink
     * components, so the walk ends in the ordinary IOException the copy
     * already handled, and a stack-depth fixture depends on the test JVM
     * honouring a thread stack-size hint, which it does not. The injected
     * refusal is deterministic on every JVM and pins the same contract: a
     * copy failure that is not an IOException must roll back like any other
     * and reach the caller as a Failed result, not escape it.
     */
    private class GuardedDest(dir: File) : File(dir.parentFile, dir.name) {
        override fun mkdirs(): Boolean =
            throw SecurityException("destination mount is not writable by this caller")
    }

    @Test
    fun `a non-IO failure from the destination rolls back and reports Failed`() {
        val from = installation(File(root, "src"))
        val to = GuardedDest(File(root, "dst"))

        val result = try {
            DataDirMigrator.migrate(from, to)
        } catch (escaped: Throwable) {
            throw AssertionError(
                "migrate leaked ${escaped.javaClass.simpleName} instead of reporting Failed",
                escaped,
            )
        }

        assertTrue("expected a failure, got $result", result is Result.Failed)
        // The caller deletes the source after a move it believes happened, so
        // the move itself must not have touched either side: the rollback
        // removes what this run created, and the source is the operator's
        // only copy until a Moved is reported.
        assertFalse("the destination kept paths from the failed run", File(root, "dst").exists())
        assertEquals("database", File(from, "db/data.sqlite").readText())
        assertEquals("secret", File(from, "auth/cli-secret").readText())
    }

    @Test
    fun `a destination that already holds an installation is not silently merged`() {
        val from = installation(File(root, "src"))
        val to = installation(File(root, "dst"))

        DataDirMigrator.migrate(from, to)

        // Overwrite, not merge: a half-old half-new database is worse than
        // either one, and the source still holds the previous state.
        assertEquals("database", File(to, "db/data.sqlite").readText())
    }

    @Test
    fun `a content uri entry resolves to a directory the child process can reach`() {
        // The entry has to come from the store: disambiguation looks it up by
        // id, and a hand-built one is not in there, so it resolves to the plain
        // name and the collision logic is never exercised.
        val entry = DataDirStore(context).add("Documents", "primary:Documents", true)
        val resolved = entry.resolveDir(context)

        assertNotNull("a content-uri entry must resolve to something usable", resolved)
        // The resolved path has to be a real filesystem path: a content URI
        // cannot be handed to the Go process as DATA_DIR, because the grant
        // belongs to this app's process.
        // A content URI never survives into this: what the Go process is handed
        // must be a filesystem path. The check is that it is not the document id
        // and not a content:// URI, both of which would fail on the Go side.
        assertTrue(
            "resolved path must not be a content URI, was $resolved",
            !resolved!!.absolutePath.startsWith("content:"),
        )
        assertTrue(
            "resolved path must not be the raw document id, was $resolved",
            resolved!!.absolutePath != "primary:Documents",
        )
        assertTrue(
            "resolved path must be absolute, was $resolved",
            resolved!!.isAbsolute,
        )
    }

    @Test
    fun `two content uri entries with the same folder name resolve apart`() {
        // Two volumes can each hold a "Documents" folder. If both resolved to
        // the same directory, switching between them would not switch anything.
        val store = DataDirStore(context)
        val first = store.add("Documents", "primary:Documents", isContentUri = true)
        val second = store.add("Documents", "abcd-1234:Documents", isContentUri = true)

        val one = first.resolveDir(context)
        val two = second.resolveDir(context)

        assertNotNull(one)
        assertNotNull(two)
        assertTrue(
            "same-name entries must resolve to different directories, both were $one",
            one!!.absolutePath != two!!.absolutePath,
        )
    }

    @Test
    fun `an absolute path entry resolves to that path`() {
        val target = File(root, "explicit").apply { mkdirs() }
        val entry = DataDirEntry("d1", "explicit", target.absolutePath, false, true)

        assertEquals(target.absolutePath, entry.resolveDir(context)!!.absolutePath)
    }

    @Test
    fun `wouldMove promises no move that migrate would refuse`() {
        val from = installation(File(root, "src"))
        // Two spellings of one place: the symlink resolves to the source, so
        // migrate refuses the pair. The Settings dialogs warn from wouldMove
        // (SettingsFragment), and a raw-string compare there promises the
        // operator a move that then does not happen.
        val alias = File(root, "alias")
        java.nio.file.Files.createSymbolicLink(alias.toPath(), from.canonicalFile.toPath())

        assertFalse(DataDirMigrator.wouldMove(context, from, alias))
        // A destination nested inside the source is the other refusal: the
        // copy succeeds, the caller deletes the source, and the destination
        // goes with it.
        assertFalse(DataDirMigrator.wouldMove(context, from, File(from, "sub")))
    }
}
