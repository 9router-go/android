package go.ninerouter.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Covers exporting and restoring a gateway database.
 *
 * The cases that matter are the ones where a bug destroys data: an archive that
 * carries the WAL sidecar (so a restore does not roll the database back to an
 * older state), a restore of a file that is not a backup (which must leave the
 * live database alone), and a WAL left behind after a restore (which would apply
 * yesterday's pages on top of the restored database).
 *
 * The class under test takes `File` and streams, which is what makes it
 * testable at all; it runs under Robolectric only so its fixtures can live in
 * the app's own cache instead of the host's temp directory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataDirBackupTest {

    /** Every unique directory this class made, deleted in [tearDown]. */
    private val made = mutableListOf<File>()

    /** The 16 bytes a real SQLite database opens with. */
    private val SQLITE_MAGIC = "SQLite format 3\u0000"

    /**
     * A directory unique to this test method.
     *
     * `createTempFile(...).parentFile` returns the system temp directory for
     * every call, which made all the tests share one `Temp/db`: the first test
     * to run left a database behind and the next one restored into it, so
     * assertions passed or failed depending on execution order. The name comes
     * from the test, which makes an ordering bug visible instead of invisible.
     */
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
        File(RuntimeEnvironment.getApplication().cacheDir, "ddb-$tag-${System.nanoTime()}")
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
     * fails. The cut is the tmpdir *root* and not the whole temp tree: the
     * app cache Robolectric hands out is itself rooted under java.io.tmpdir,
     * and a test like this one that ran on a phone-shaped host has to write
     * where that host's cacheDir points.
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

    /** A database directory with all three SQLite files present. */
    private fun dbDir(dir: File): File {
        val db = File(dir, "db")
        db.mkdirs()
        File(db, "data.sqlite").writeText(db("database-bytes"))
        File(db, "data.sqlite-wal").writeBytes(wal())
        File(db, "data.sqlite-shm").writeText("shm-bytes")
        return db
    }

    /**
     * A write-ahead log the way SQLite writes one beside a 512-byte-page
     * database: the archive carries it and a restore of the archive has to
     * accept it - a garbage WAL is what the plausibility read
     * [DataDirRestoreValidationTest] pins refuses. The salts and checksums
     * stay zero; the plausibility read does not checksum.
     */
    private fun wal(): ByteArray {
        val wal = ByteArray(32 + 24 + 512)
        byteArrayOf(0x37, 0x7f, 0x06, 0x82.toByte()).copyInto(wal)
        wal[5] = 0x2d // file format 3007000, big-endian
        wal[6] = 0xe2.toByte()
        wal[7] = 0x18
        wal[10] = 0x02 // page size 512, big-endian
        return wal
    }

    /**
     * A database file: the magic every SQLite database opens with, then the
     * bytes this test tells apart.
     *
     * [DataDirBackup.restore] reads the header, not the magic alone, so a
     * fixture without a self-consistent one is a fixture the fixed code
     * refuses - and a restore test that only ever fed magic-plus-text under
     * the database names would have kept passing either way.
     */
    private fun db(payload: String, pages: Int = 1): String {
        val head = ByteArray(512 * pages)
        SQLITE_MAGIC.toByteArray(Charsets.ISO_8859_1).copyInto(head)
        head[16] = 0x02 // page size 512, big-endian
        head[17] = 0x00
        head[27] = 0x01 // change counter
        head[28] = (pages shr 24).toByte()
        head[29] = (pages shr 16).toByte()
        head[30] = (pages shr 8).toByte()
        head[31] = pages.toByte() // in-header database size in pages
        head[95] = 0x01 // version-valid-for, so that size is authoritative
        payload.toByteArray(Charsets.UTF_8).copyInto(head, 100)
        return String(head, Charsets.ISO_8859_1)
    }

    @Test
    fun `an export carries the database and its WAL sidecar together`() {
        val db = dbDir(uniqueDir("src1"))
        val out = ByteArrayOutputStream()

        val result = DataDirBackup.export(db, out)

        assertTrue("expected an export, got $result", result is DataDirBackup.Result.Exported)
        val names = ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            val found = mutableListOf<String>()
            var entry = zip.nextEntry
            while (entry != null) {
                found += entry.name
                zip.closeEntry()
                entry = zip.nextEntry
            }
            found
        }
        // The WAL is part of the database's current state. An archive without it
        // restores a database that has lost every recent write.
        assertTrue("archive must carry the WAL sidecar, had $names", names.contains("data.sqlite-wal"))
        assertTrue("archive must carry the database", names.contains("data.sqlite"))
    }

    @Test
    fun `an export with no database fails rather than writing an empty archive`() {
        val empty = uniqueDir("no-db")
        empty.mkdirs()

        val result = DataDirBackup.export(File(empty, "db"), ByteArrayOutputStream())

        // An empty archive would restore into a database with no tables, which is
        // worse than saying there is nothing to back up.
        assertTrue("expected a failure, got $result", result is DataDirBackup.Result.Failed)
    }

    @Test
    fun `a restore brings back the database, the WAL and the shm`() {
        val source = dbDir(uniqueDir("src2"))
        val archive = ByteArrayOutputStream()
        DataDirBackup.export(source, archive)

        // A different live database, so the restore has something to replace.
        val target = dbDir(uniqueDir("dst1"))
        File(target, "data.sqlite").writeText("current-database")

        val result = DataDirBackup.restore(ByteArrayInputStream(archive.toByteArray()), target)

        assertEquals(DataDirBackup.Result.Restored, result)
        assertEquals(db("database-bytes"), File(target, "data.sqlite").readText())
        assertTrue("the restored WAL is not the archive's", File(target, "data.sqlite-wal").readBytes().contentEquals(wal()))
        assertEquals("shm-bytes", File(target, "data.sqlite-shm").readText())
    }

    @Test
    fun `a restore leaves no stale WAL behind`() {
        val source = dbDir(uniqueDir("src3"))
        val archive = ByteArrayOutputStream()
        DataDirBackup.export(source, archive)

        val target = dbDir(uniqueDir("dst2"))
        // A WAL with content the restored database never wrote. If it survived,
        // SQLite would replay it on top of the restored database.
        File(target, "data.sqlite-wal").writeText("stale-wal")

        DataDirBackup.restore(ByteArrayInputStream(archive.toByteArray()), target)

        assertTrue("the restored WAL is not the archive's", File(target, "data.sqlite-wal").readBytes().contentEquals(wal()))
    }

    @Test
    fun `restoring a file that is not a backup leaves the live database alone`() {
        val target = dbDir(uniqueDir("dst3"))
        val original = File(target, "data.sqlite").readText()

        val result = DataDirBackup.restore(
            ByteArrayInputStream("not a zip archive at all".toByteArray()),
            target,
        )

        // Restoring is destructive, so the failure mode has to be "nothing
        // happened". An operator who picked the wrong file must still have their
        // database.
        assertTrue("expected a failure, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, File(target, "data.sqlite").readText())
    }

    @Test
    fun `restoring an empty archive leaves the live database alone`() {
        val target = dbDir(uniqueDir("dst4"))
        val original = File(target, "data.sqlite").readText()
        val empty = ByteArrayOutputStream()
        ZipOutputStream(empty).use { }

        val result = DataDirBackup.restore(ByteArrayInputStream(empty.toByteArray()), target)

        assertTrue("expected a failure, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, File(target, "data.sqlite").readText())
    }

    @Test
    fun `an archive entry that tries to escape the database directory is not written`() {
        // A zip entry named "../cli-secret" would otherwise be written outside the
        // database directory. Only the names this class wrote are accepted.
        val outside = uniqueDir("parent")
        outside.mkdirs()
        val target = File(outside, "db")
        target.mkdirs()
        File(target, "data.sqlite").writeText("current")
        File(outside, "cli-secret").writeText("original-secret")

        val malicious = ByteArrayOutputStream()
        ZipOutputStream(malicious).use { zip ->
            zip.putNextEntry(ZipEntry("../cli-secret"))
            zip.write("replaced-secret".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("data.sqlite"))
            zip.write(db("restored").toByteArray())
            zip.closeEntry()
        }

        DataDirBackup.restore(ByteArrayInputStream(malicious.toByteArray()), target)

        assertEquals("original-secret", File(outside, "cli-secret").readText())
    }

    @Test
    fun `an entry that inflates past the bound fails and leaves the live database byte-identical`() {
        val target = dbDir(uniqueDir("dst-cap"))
        val original = File(target, "data.sqlite").readText()

        // A defensible archive otherwise - valid SQLite header, correct entry
        // name - with an entry that inflates far past eight times the bound's
        // floor. This is the shape of an archive from a chat message: it passes
        // every name and magic check, and only its size gives it away.
        val greedy = ByteArrayOutputStream()
        ZipOutputStream(greedy).use { zip ->
            zip.putNextEntry(ZipEntry("data.sqlite"))
            zip.write(db("restored").toByteArray())
            zip.write(ByteArray(16 shl 20))
            zip.closeEntry()
        }

        val result = DataDirBackup.restore(ByteArrayInputStream(greedy.toByteArray()), target)

        assertTrue("expected a failure, got $result", result is DataDirBackup.Result.Failed)
        assertTrue(
            "reason was ${(result as DataDirBackup.Result.Failed).reason}",
            (result as DataDirBackup.Result.Failed).reason.contains("larger than the restore allows"),
        )
        // The failure happens while the entry is being read - no swap, no
        // staging directory left behind, and the live database byte-identical.
        assertEquals(original, File(target, "data.sqlite").readText())
        assertEquals(listOf("db"), target.parentFile!!.listFiles()!!.map { it.name }.sorted())
    }

    @Test
    fun `the suggested backup name is chronological and readable`() {
        val name = DataDirBackup.suggestedName(now = 0L)

        // Sortable by name, and not a bare timestamp the operator cannot read.
        assertTrue("name was $name", name.startsWith("9router-backup-"))
        assertTrue("name was $name", name.endsWith(".zip"))
    }

    @Test
    fun `a restore round-trips a database written by an export`() {
        val source = dbDir(uniqueDir("src4"))
        File(source, "data.sqlite").writeText(db("operator-database"))
        val archive = ByteArrayOutputStream()
        DataDirBackup.export(source, archive)

        val target = File(uniqueDir("round-trip-dst"), "db").apply { mkdirs() }
        target.mkdirs()

        assertEquals(DataDirBackup.Result.Restored, DataDirBackup.restore(ByteArrayInputStream(archive.toByteArray()), target))
        assertEquals(db("operator-database"), File(target, "data.sqlite").readText())
        assertNotNull(ZipInputStream(ByteArrayInputStream(archive.toByteArray())).nextEntry)
    }

    @Test
    fun `a rename that cannot put the restored database in place leaves the live one intact`() {
        // A regular file where the database directory should be. The rename
        // that moves the restored copy into place fails on it, and that is the
        // failure the old delete-then-rename order used to answer by deleting
        // the only copy first.
        val target = File(uniqueDir("dst-rename"), "db")
        target.parentFile!!.mkdirs()
        target.writeText("live-database")

        val source = dbDir(uniqueDir("src-rename"))
        val archive = ByteArrayOutputStream()
        DataDirBackup.export(source, archive)

        val result = DataDirBackup.restore(ByteArrayInputStream(archive.toByteArray()), target)

        assertTrue("expected a failure, got $result", result is DataDirBackup.Result.Failed)
        assertEquals("live-database", target.readText())

        // The operator's next attempt has to work: with the path free, the
        // same archive restores.
        target.delete()
        assertEquals(
            DataDirBackup.Result.Restored,
            DataDirBackup.restore(ByteArrayInputStream(archive.toByteArray()), target),
        )
        assertEquals(db("database-bytes"), File(target, "data.sqlite").readText())
        assertTrue("the restored WAL is not the archive's", File(target, "data.sqlite-wal").readBytes().contentEquals(wal()))
        assertEquals("shm-bytes", File(target, "data.sqlite-shm").readText())
    }

    @Test
    fun `a live database that cannot be moved aside survives a failed restore`() {
        val root = uniqueDir("dst-aside")
        val target = dbDir(root)
        val original = target.listFiles()!!.associate { it.name to it.readText() }
        // A file where the live database is to be renamed aside to. The rename
        // fails on it — a regular file where a directory rename targets is a
        // failure no privilege level ignores — so the restore has to give up
        // before touching the live database.
        File(root, "${target.name}.restore-old").writeText("in the way")

        val source = dbDir(uniqueDir("src-aside"))
        val archive = ByteArrayOutputStream()
        DataDirBackup.export(source, archive)

        val result = DataDirBackup.restore(ByteArrayInputStream(archive.toByteArray()), target)

        assertTrue("expected a failure, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, target.listFiles()!!.associate { it.name to it.readText() })
        // The reason names the path that blocked the rename: "once the way is
        // clear" without a file name leaves the operator guessing which of the
        // sidecars, the WAL or a leftover restore-old to remove.
        assertTrue(
            "reason was ${(result as DataDirBackup.Result.Failed).reason}",
            (result as DataDirBackup.Result.Failed).reason.contains("restore-old"),
        )
        // No staging directory and no half-done swap left behind.
        assertEquals(listOf("db", "db.restore-old"), root.listFiles()!!.map { it.name }.sorted())

        // Once the way is clear the restore succeeds, sidecars included.
        File(root, "${target.name}.restore-old").delete()
        assertEquals(
            DataDirBackup.Result.Restored,
            DataDirBackup.restore(ByteArrayInputStream(archive.toByteArray()), target),
        )
        assertEquals(db("database-bytes"), File(target, "data.sqlite").readText())
        assertTrue("the restored WAL is not the archive's", File(target, "data.sqlite-wal").readBytes().contentEquals(wal()))
        assertEquals("shm-bytes", File(target, "data.sqlite-shm").readText())
    }

    @Test
    fun `an export leaves the caller's stream open`() {
        // The class doc says the caller closes the stream: the activity opens
        // it against a document URI and reuse after the call dies on a handle
        // that is already closed.
        val db = dbDir(uniqueDir("caller-out"))
        val out = TrackingOutputStream()

        val result = DataDirBackup.export(db, out)

        assertTrue("expected an export, got $result", result is DataDirBackup.Result.Exported)
        assertFalse("export closed the caller's stream", out.closed)
    }

    @Test
    fun `a restore leaves the caller's stream open`() {
        val source = dbDir(uniqueDir("caller-src"))
        val archive = ByteArrayOutputStream()
        DataDirBackup.export(source, archive)

        val target = dbDir(uniqueDir("caller-dst"))
        File(target, "data.sqlite").writeText("current-database")
        val input = TrackingInputStream(ByteArrayInputStream(archive.toByteArray()))

        val result = DataDirBackup.restore(input, target)

        assertEquals(DataDirBackup.Result.Restored, result)
        assertFalse("restore closed the caller's stream", input.closed)
    }

    @Test
    fun `an interrupted restore leaves no staging copy for the next run to inherit`() {
        // A restore cut off by a force-stop: the catch deletes only the run's
        // own staging directory, so the copy an interrupted restore had
        // already written stays in the gateway's data directory and nothing
        // ever prunes it.
        val root = uniqueDir("dst-leftover")
        val target = dbDir(root)
        File(target, "data.sqlite").writeText("current-database")
        val stale = File(root, "${target.name}.restore-1").apply { mkdirs() }
        File(stale, "data.sqlite").writeText(db("interrupted-copy"))
        // The swap's aside slot. A run stopped after moving the live database
        // aside never reaches the delete at the end, and the matching staging
        // is gone, so an empty `restore-old` is what is left of it.
        File(root, "${target.name}.restore-old").mkdirs()

        val source = dbDir(uniqueDir("src-leftover"))
        val archive = ByteArrayOutputStream()
        DataDirBackup.export(source, archive)

        val result = DataDirBackup.restore(ByteArrayInputStream(archive.toByteArray()), target)

        assertEquals(DataDirBackup.Result.Restored, result)
        assertEquals(db("database-bytes"), File(target, "data.sqlite").readText())
        // One interrupted restore must not accumulate copies inside the
        // gateway's data directory: the next restore prunes what it left.
        assertEquals(
            listOf("db"),
            root.listFiles()!!.map { it.name }.sorted(),
        )
    }

    @After
    fun tearDown() {
        made.forEach { it.deleteRecursively() }
        made.clear()
    }
}

/** An OutputStream that records whether close() reached it. */
private class TrackingOutputStream : OutputStream() {
    private val bytes = ByteArrayOutputStream()
    var closed = false
        private set

    fun toByteArray(): ByteArray = bytes.toByteArray()

    override fun write(b: Int) = bytes.write(b)
    override fun write(b: ByteArray, off: Int, len: Int) = bytes.write(b, off, len)
    override fun close() {
        closed = true
    }
}

/** An InputStream that records whether close() reached it. */
private class TrackingInputStream(private val delegate: InputStream) : InputStream() {
    var closed = false
        private set

    override fun read(): Int = delegate.read()
    override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
    override fun close() {
        closed = true
    }
}
