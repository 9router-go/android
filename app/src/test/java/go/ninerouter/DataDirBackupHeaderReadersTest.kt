package go.ninerouter.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * be16 / be32 - the big-endian readers every SQLite header field is decoded
 * with - as units, and the restore fixtures that prove the fields they read.
 *
 * The page size (offset 16), the in-header page count (offset 28) and the
 * change counter / version-valid-for pair (offsets 24 and 92) are what decide
 * whether an entry is a self-consistent database: a wrong endianness or a
 * wrong offset either refuses a good backup or accepts a truncated one, on
 * the path that replaces the live database. A restore fixture whose declared
 * count disagrees with its bytes is the refusal that has teeth.
 *
 * No Android types are involved, so this runs as a plain JVM test.
 */
class DataDirBackupHeaderReadersTest {

    /** The 16 bytes every SQLite database opens with. */
    private val magic = "SQLite format 3\u0000"

    private fun uniqueDir(tag: String): File =
        File(System.getProperty("java.io.tmpdir"), "ddb-be-$tag-${System.nanoTime()}").apply { mkdirs() }

    /** A live database directory whose content a failed restore must keep. */
    private fun liveDb(): File {
        val db = File(uniqueDir("live"), "db").apply { mkdirs() }
        File(db, "data.sqlite").writeText(magic + "live-database")
        File(db, "data.sqlite-wal").writeText("live-wal")
        return db
    }

    /**
     * A database file whose header is self-consistent for [length] bytes.
     *
     * [pageSizeRaw] is the raw be16 at offset 16 - `2` for 512, `1` for the
     * 65536 the raw field cannot otherwise spell. [pages] is the in-header
     * page count, so the header is authoritative only while
     * `pageSize * pages == length`.
     */
    private fun header(length: Int, pageSizeRaw: Int, pages: Int): String {
        val head = ByteArray(length)
        magic.toByteArray(Charsets.ISO_8859_1).copyInto(head)
        head[16] = (pageSizeRaw shr 8).toByte()
        head[17] = pageSizeRaw.toByte()
        head[27] = 0x01 // change counter
        head[28] = (pages shr 24).toByte()
        head[29] = (pages shr 16).toByte()
        head[30] = (pages shr 8).toByte()
        head[31] = pages.toByte() // in-header database size in pages
        head[95] = 0x01 // version-valid-for, so that size is authoritative
        return String(head, Charsets.ISO_8859_1)
    }

    /** An archive carrying [payload] under the database's own name. */
    private fun archive(payload: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("data.sqlite"))
            zip.write(payload.toByteArray(Charsets.ISO_8859_1))
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    @Test
    fun `be16 reads two bytes big-endian and unsigned`() {
        // The page-size field, as a real header spells it: 512 is 0x0200, and
        // a little-endian read answers 2 - a page size the check then refuses.
        assertEquals(0x0200, DataDirBackup.be16(byteArrayOf(0x02, 0x00), 0))
        assertEquals(0x0000, DataDirBackup.be16(byteArrayOf(0x00, 0x00), 0))
        // The sign bit of the high byte must not leak into the int.
        assertEquals(65295, DataDirBackup.be16(byteArrayOf(0xFF.toByte(), 0x0F), 0))
        assertEquals(0xFFFF, DataDirBackup.be16(byteArrayOf(0xFF.toByte(), 0xFF.toByte()), 0))
        // And the read is at the offset it is handed, not always zero.
        assertEquals(
            0xBBCC,
            DataDirBackup.be16(byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()), 1),
        )
    }

    @Test
    fun `be32 reads four bytes big-endian into an unsigned long`() {
        assertEquals(0L, DataDirBackup.be32(byteArrayOf(0, 0, 0, 0), 0))
        assertEquals(256L, DataDirBackup.be32(byteArrayOf(0, 0, 1, 0), 0))
        assertEquals(16777216L, DataDirBackup.be32(byteArrayOf(1, 0, 0, 0), 0))
        // A page count that reaches the top of the word: an int read answers
        // -1 here and the size comparison refuses a real backup.
        assertEquals(
            4294967295L,
            DataDirBackup.be32(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()), 0),
        )
        assertEquals(
            305419896L,
            DataDirBackup.be32(byteArrayOf(0, 0, 0, 0, 0x12, 0x34, 0x56, 0x78), 4),
        )
    }

    @Test
    fun `each reader takes exactly its own width from a short array`() {
        // A two-byte array is a complete be16 and a four-byte array a
        // complete be32: the header fields sit at 92..95 of a 100-byte
        // header, so a reader that reached one byte wider read a field it
        // was never named for.
        assertEquals(0x0A0B, DataDirBackup.be16(byteArrayOf(0x0A, 0x0B), 0))
        assertEquals(
            3735928559L,
            DataDirBackup.be32(byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()), 0),
        )
    }

    @Test
    fun `an archive whose declared page count disagrees with its bytes is refused`() {
        // The header declares four 512-byte pages - 2048 bytes - and the
        // entry carries one. Replacing the live database with it is the
        // truncated-backup restore this class documents refusing.
        val target = liveDb()
        val original = target.listFiles()!!.associate { it.name to it.readText() }

        val result = DataDirBackup.restore(
            ByteArrayInputStream(archive(header(length = 512, pageSizeRaw = 2, pages = 4))),
            target,
        )

        assertTrue("expected a refusal, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, target.listFiles()!!.associate { it.name to it.readText() })
        // Nothing of the staging copy survives a refusal.
        assertEquals(listOf("db"), target.parentFile!!.listFiles()!!.map { it.name }.sorted())
    }

    @Test
    fun `a database whose encoded 65536 page size is complete is restored`() {
        // The page-size field spells 65536 as 1, the one value its raw bits
        // cannot hold. A reader that skipped the encoding would answer 1 -
        // an invalid page size - and refuse a real database.
        val target = liveDb()

        val result = DataDirBackup.restore(
            ByteArrayInputStream(archive(header(length = 65536, pageSizeRaw = 1, pages = 1))),
            target,
        )

        assertEquals(DataDirBackup.Result.Restored, result)
        assertEquals(
            header(length = 65536, pageSizeRaw = 1, pages = 1),
            File(target, "data.sqlite").readText(),
        )
    }

    @Test
    fun `a database whose declared encoded page size is truncated is refused`() {
        // Declares 65536 bytes and carries 512: the same disagreement, on
        // the size only reachable through the encoding.
        val target = liveDb()
        val original = target.listFiles()!!.associate { it.name to it.readText() }

        val result = DataDirBackup.restore(
            ByteArrayInputStream(archive(header(length = 512, pageSizeRaw = 1, pages = 1))),
            target,
        )

        assertTrue("expected a refusal, got $result", result is DataDirBackup.Result.Failed)
        assertEquals(original, target.listFiles()!!.associate { it.name to it.readText() })
    }
}