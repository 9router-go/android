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
 * No Android types are involved, so this runs as a plain JVM test.
 */
class DataDirRestoreValidationTest {

    /** The 16 bytes a real SQLite database opens with. */
    private val magic = "SQLite format 3\u0000"

    private fun uniqueDir(tag: String): File =
        File(System.getProperty("java.io.tmpdir"), "drv-$tag-${System.nanoTime()}").apply { mkdirs() }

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
        // never works.
        val target = liveDb(uniqueDir("accepted"))
        val bytes = archive(magic + "restored-database")

        val result = DataDirBackup.restore(ByteArrayInputStream(bytes), target)

        assertEquals(DataDirBackup.Result.Restored, result)
        assertEquals(magic + "restored-database", File(target, "data.sqlite").readText())
        assertEquals("wal-bytes", File(target, "data.sqlite-wal").readText())
    }
}