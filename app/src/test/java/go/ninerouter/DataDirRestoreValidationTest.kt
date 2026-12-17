package go.ninerouter.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * What [DataDirBackup.restore] accepts as a database backup.
 *
 * The class documents the safety property it is trusted with: an archive that
 * is not a database, or that is truncated, must leave the live one alone. The
 * entry-name check only ever proved the names, and a zip is a zip - any file
 * can be renamed `data.sqlite` inside one. So an operator who picked the wrong
 * file (a text export, a truncated download, an archive half-written by a
 * crashed share) had it swapped in over their live database, and the screen
 * reported `Restored`.
 *
 * The magic read fixed the names, and proved the first 16 bytes and nothing
 * else: a download that stopped after the first page opens with the same
 * magic, and restored over the live database all the same. The fixtures here
 * carry real headers so the check is proven from both sides.
 *
 * Reads and writes `File` alone; it runs under Robolectric only so its
 * fixtures can live in the app's own cache instead of the host's temp
 * directory, where every run would otherwise leave a permanent tree.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataDirRestoreValidationTest {

    /** Every unique directory this class made, deleted in [tearDown]. */
    private val made = mutableListOf<File>()

    /** The 16 bytes a real SQLite database opens with. */
    private val magic = "SQLite format 3\u0000"

    /**
     * A database file whose header is self-consistent: the magic, a page
     * size, and an in-header page count the file's length meets.
     *
     * [DataDirBackup.restore] reads the header, not the magic alone, so this
     * is what a fixture must be for the fixed code to restore it - and a
     * fixture that is only the magic is what passes the unfixed code, which
     * is the whole defect.
     */
    private fun validDb(payload: String, pages: Int = 1): String {
        val head = ByteArray(512 * pages)
        magic.toByteArray(Charsets.ISO_8859_1).copyInto(head)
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

    /**
     * A directory unique to this test method, under the app's own cache.
     *
     * It used to live in `java.io.tmpdir`: the name is unique per run by
     * nanoTime, so nothing ever overwrote one and every run left its trees
     * behind for good. It also failed outright on a host whose tmp is
     * read-only, noexec or bounded, which is what a hardened CI runner is.
     */
    private fun uniqueDir(tag: String): File =
        File(RuntimeEnvironment.getApplication().cacheDir, "drv-$tag-${System.nanoTime()}")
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

    /** A live database directory whose content a failed restore must keep. */
    private fun liveDb(dir: File): File {
        val db = File(dir, "db").apply { mkdirs() }
        File(db, "data.sqlite").writeText(magic + "live-database")
        File(db, "data.sqlite-wal").writeText("live-wal")
        return db
    }

    /** An archive carrying [payload] under the database's own name. */
    private fun archive(payload: String, wal: String? = "wal-bytes"): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("data.sqlite"))
            zip.write(payload.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            if (wal != null) {
                zip.putNextEntry(ZipEntry("data.sqlite-wal"))
                zip.write(wal.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /**
     * A self-consistent database of [pages] pages of [pageSize] bytes, as raw
     * bytes. The header names a page size the file's length is a multiple of,
     * so [DataDirBackup.restore]'s header read accepts it only as a whole -
     * and a page size of 65536 is written the way SQLite writes it, as 1.
     */
    private fun validDbBytes(payload: String, pages: Int, pageSize: Int): ByteArray {
        val head = ByteArray(pageSize * pages)
        magic.toByteArray(Charsets.ISO_8859_1).copyInto(head)
        val encoded = if (pageSize == 65536) 1 else pageSize
        head[16] = (encoded shr 8).toByte()
        head[17] = encoded.toByte()
        head[27] = 0x01 // change counter
        head[28] = (pages shr 24).toByte()
        head[29] = (pages shr 16).toByte()
        head[30] = (pages shr 8).toByte()
        head[31] = pages.toByte() // in-header database size in pages
        head[95] = 0x01 // version-valid-for, so that size is authoritative
        payload.toByteArray(Charsets.UTF_8).copyInto(head, 100)
        return head
    }

    /**
     * An archive whose entries carry their size in the entry itself.
     *
     * A STORED entry's size is read from the archive's own header, which is
     * what a backup written by any ordinary tool declares; a DEFLATED entry
     * written as a stream carries no size until it has been read to the end.
     */
    private fun storedArchive(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, bytes) ->
                val entry = ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /**
     * A write-ahead log the way SQLite writes one: the 32-byte header -
     * magic, format, page size - plus [frames] whole frames of
     * [pageSize]-byte pages. The salts and checksums stay zero: the
     * plausibility read does not checksum, and zero is a value the salt
     * fields of a fresh WAL do carry.
     */
    private fun validWalBytes(pageSize: Int, frames: Int = 0): ByteArray {
        val wal = ByteArray(32 + frames * (24 + pageSize))
        byteArrayOf(0x37, 0x7f, 0x06, 0x82.toByte()).copyInto(wal)
        wal[4] = 0x00
        wal[5] = 0x2d // file format 3007000, big-endian
        wal[6] = 0xe2.toByte()
        wal[7] = 0x18
        wal[8] = (pageSize shr 24).toByte()
        wal[9] = (pageSize shr 16).toByte()
        wal[10] = (pageSize shr 8).toByte()
        wal[11] = pageSize.toByte()
        return wal
    }

    @Test
    fun `an archive whose database is a renamed file leaves the live one alone`() {
        val target = liveDb(uniqueDir("renamed"))
        val original = target.listFiles()!!.associate { it.name to it.readText() }

        val result = DataDirBackup.restore(
            ByteArrayInputStream(archive("not a database at all")),
            target,
        )

        assertTrue("expected a refusal, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, target.listFiles()!!.associate { it.name to it.readText() })
        // Nothing of the staging copy survives a refusal.
        assertEquals(listOf("db"), target.parentFile!!.listFiles()!!.map { it.name }.sorted())
    }

    @Test
    fun `an archive with an empty database entry leaves the live one alone`() {
        val target = liveDb(uniqueDir("empty-entry"))
        val original = target.listFiles()!!.associate { it.name to it.readText() }

        val result = DataDirBackup.restore(
            ByteArrayInputStream(archive("")),
            target,
        )

        assertTrue("expected a refusal, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, target.listFiles()!!.associate { it.name to it.readText() })
    }

    @Test
    fun `a database that opens with the magic is restored`() {
        // The other side of the same check: the read must not refuse a real
        // database, or the fix would trade a destructive restore for one that
        // never works. The -wal travels with it, so it is a real WAL too - a
        // garbage one is what the WAL cases below refuse.
        val target = liveDb(uniqueDir("accepted"))
        val db = validDbBytes("restored-database", pages = 1, pageSize = 512)
        val wal = validWalBytes(pageSize = 512, frames = 1)

        val result = DataDirBackup.restore(
            ByteArrayInputStream(storedArchive("data.sqlite" to db, "data.sqlite-wal" to wal)),
            target,
        )

        assertEquals(DataDirBackup.Result.Restored, result)
        assertTrue(
            "the restored database is not the archive's",
            File(target, "data.sqlite").readBytes().contentEquals(db),
        )
        assertTrue(
            "the restored WAL is not the archive's",
            File(target, "data.sqlite-wal").readBytes().contentEquals(wal),
        )
    }

    @Test
    fun `a truncated database leaves the live one alone`() {
        // A download that stopped after the first page: the magic is there,
        // the second page the header counts is not. The magic read answered
        // "database" for it and swapped it in over the live one, reporting
        // Restored - the truncated-backup case this class documents refusing.
        val target = liveDb(uniqueDir("truncated"))
        val original = target.listFiles()!!.associate { it.name to it.readText() }

        val result = DataDirBackup.restore(
            ByteArrayInputStream(archive(validDb("restored-database", pages = 2).take(512))),
            target,
        )

        assertTrue("expected a refusal, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, target.listFiles()!!.associate { it.name to it.readText() })
        // Nothing of the staging copy survives a refusal.
        assertEquals(listOf("db"), target.parentFile!!.listFiles()!!.map { it.name }.sorted())
    }

    @Test
    fun `a first restore of a large database is not refused by the fresh-install cap`() {
        // 130 pages of 65536 bytes = 8519680 bytes: bigger than the 8MB a data
        // directory with no live database allows (the 1MB floor times eight),
        // so the entry cap measured only against the database this restore
        // replaces refused a legitimate first restore before the swap. The
        // entry declares its own size, and that declaration is the bound.
        val target = File(uniqueDir("fresh-large"), "db") // no live database inside
        val db = validDbBytes("restored-database", pages = 130, pageSize = 65536)

        val result = DataDirBackup.restore(
            ByteArrayInputStream(storedArchive("data.sqlite" to db)),
            target,
        )

        assertEquals(DataDirBackup.Result.Restored, result)
        assertTrue(
            "the restored database is not the archive's",
            File(target, "data.sqlite").readBytes().contentEquals(db),
        )
    }

    @Test
    fun `an archive whose WAL is not a WAL leaves the live one alone`() {
        // The -wal entry was copied through unvalidated while the database
        // beside it was held to a header read: any file renamed
        // `data.sqlite-wal` swapped in with the database, and the gateway
        // then opened it against a log it cannot apply - losing every frame
        // the real log held.
        val target = liveDb(uniqueDir("wal-not-wal"))
        val original = target.listFiles()!!.associate { it.name to it.readText() }

        val result = DataDirBackup.restore(
            ByteArrayInputStream(
                storedArchive(
                    "data.sqlite" to validDbBytes("restored-database", pages = 1, pageSize = 512),
                    "data.sqlite-wal" to "not a write-ahead log".toByteArray(),
                ),
            ),
            target,
        )

        assertTrue("expected a refusal, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, target.listFiles()!!.associate { it.name to it.readText() })
        assertEquals(listOf("db"), target.parentFile!!.listFiles()!!.map { it.name }.sorted())
    }

    @Test
    fun `an archive whose WAL is cut mid-frame leaves the live one alone`() {
        // A valid header over a frame that never finished: the magic and the
        // page size hold, so only the length - the header plus a whole
        // number of frames - says the log is incomplete.
        val target = liveDb(uniqueDir("wal-truncated"))
        val original = target.listFiles()!!.associate { it.name to it.readText() }

        val result = DataDirBackup.restore(
            ByteArrayInputStream(
                storedArchive(
                    "data.sqlite" to validDbBytes("restored-database", pages = 1, pageSize = 512),
                    "data.sqlite-wal" to validWalBytes(pageSize = 512, frames = 1).copyOf(32 + 24 + 100),
                ),
            ),
            target,
        )

        assertTrue("expected a refusal, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, target.listFiles()!!.associate { it.name to it.readText() })
    }

    @Test
    fun `an archive whose WAL pages do not match the database's leaves the live one alone`() {
        // A real WAL for a different database: the format holds but its
        // frames would be laid out for pages of another size than the
        // database beside it names.
        val target = liveDb(uniqueDir("wal-pages"))
        val original = target.listFiles()!!.associate { it.name to it.readText() }

        val result = DataDirBackup.restore(
            ByteArrayInputStream(
                storedArchive(
                    "data.sqlite" to validDbBytes("restored-database", pages = 1, pageSize = 512),
                    "data.sqlite-wal" to validWalBytes(pageSize = 1024, frames = 1),
                ),
            ),
            target,
        )

        assertTrue("expected a refusal, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, target.listFiles()!!.associate { it.name to it.readText() })
    }

    @After
    fun tearDown() {
        made.forEach { it.deleteRecursively() }
        made.clear()
    }
}
