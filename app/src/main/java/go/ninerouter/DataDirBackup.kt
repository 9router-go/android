package go.ninerouter.app

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Exports and restores a gateway database as a single archive.
 *
 * Why an archive and not a plain copy: the database is not one file. SQLite keeps
 * committed-but-not-yet-checkpointed pages in `data.sqlite-wal`, so copying only
 * `data.sqlite` produces a database that has silently lost every recent write.
 * The archive carries all three files (`data.sqlite`, its `-wal` and `-shm`
 * sidecars) and restores them together.
 *
 * Both operations require the gateway to be stopped. That is not caution for its
 * own sake: a running gateway holds the database open and writes to the WAL while
 * the copy runs, which yields an archive that opens and is corrupt. The caller is
 * responsible for the stop/start; this object does not touch the service.
 */
object DataDirBackup {

    /** Files that belong to the database and must travel together. */
    private val DB_FILES = listOf("data.sqlite", "data.sqlite-wal", "data.sqlite-shm")

    /**
     * The 16 bytes every SQLite database opens with.
     *
     * [restore] checks the archive's `data.sqlite` against it. Entry names are
     * not evidence: an archive is not a 9router backup because of the names it
     * carries, so the name check alone is what let a renamed text file, a
     * truncated export or a zero-length entry take the place of the live
     * database.
     */
    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1)

    /** The outcome of an export or restore, for the caller to report. */
    sealed interface Result {
        /** The archive was written. */
        data class Exported(val files: Int, val bytes: Long) : Result
        /** The database was replaced by the archive's contents. */
        data object Restored : Result
        /** Nothing happened, and the active database is untouched. */
        data class Failed(val reason: String) : Result
    }

    /** A default archive name that sorts chronologically and is readable. */
    fun suggestedName(now: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        return "9router-backup-$stamp.zip"
    }

    /**
     * Writes [dbDir]'s database files into [out] as a zip archive.
     *
     * The stream is closed by the caller, not here: it is opened against a
     * document URI the activity owns, and closing it from here would make the
     * two halves of the operation disagree about who owns the handle.
     */
    fun export(dbDir: File, out: OutputStream): Result {
        if (!File(dbDir, "data.sqlite").isFile) {
            // Nothing has been created yet. An empty archive would restore into
            // a database with no tables, which is worse than saying so.
            return Result.Failed("no database to back up yet")
        }
        var bytes = 0L
        var files = 0
        try {
            ZipOutputStream(out).use { zip ->
                DB_FILES.forEach { name ->
                    val file = File(dbDir, name)
                    if (file.isFile) {
                        zip.putNextEntry(ZipEntry(name))
                        file.inputStream().use { input -> bytes += input.copyTo(zip) }
                        zip.closeEntry()
                        files++
                    }
                }
            }
        } catch (e: IOException) {
            // No android.util.Log here: the reason travels in the Result, and the
            // only caller is a UI path that shows it. An Android import would
            // also make this class untestable on the plain JVM.
            return Result.Failed(e.message ?: e.javaClass.simpleName)
        }
        return Result.Exported(files, bytes)
    }

    /**
     * Replaces [dbDir]'s database with the one in [input].
     *
     * The archive is unpacked into a sibling directory first and swapped into
     * place only once it has been validated, and the swap moves the live
     * database aside instead of deleting it. That ordering is the whole safety
     * property: an archive that is not a database, or that is truncated, or a
     * rename that fails, must not destroy the live one. Restoring is
     * destructive, so the failure mode has to be "nothing happened".
     */
    fun restore(input: InputStream, dbDir: File): Result {
        // A sibling, not a child of dbDir: the staging directory must survive the
        // replacement of dbDir itself, and a name the zip cannot influence.
        val staging = File(dbDir.parentFile, "${dbDir.name}.restore-${System.nanoTime()}")
        var moved = 0
        try {
            staging.mkdirs()
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    // Only the names this class wrote. Anything else is either a
                    // malformed archive or a deliberate attempt to write outside
                    // the database directory through the entry name.
                    if (entry.name !in DB_FILES) {
                        zip.closeEntry()
                        entry = zip.nextEntry
                        continue
                    }
                    // A directory entry with the same name would be written as a
                    // file and fail the copy; skipping it keeps the archive honest.
                    if (!entry.isDirectory) {
                        val target = File(staging, entry.name)
                        target.outputStream().use { zip.copyTo(it) }
                        moved++
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            // An archive is not a backup because of the names it carries. The
            // magic read is what keeps the promise this class documents: an
            // archive that is not a database — a renamed text file, a
            // truncated export, a zero-length entry — has to leave the live
            // one alone, and the name check alone swapped all three in.
            val restoredDb = File(staging, "data.sqlite")
            if (moved == 0 || !restoredDb.isFile || !restoredDb.beginsWith(SQLITE_MAGIC)) {
                throw IOException("that file is not a 9router database backup")
            }
            // The live database is replaced wholesale, sidecars included: leaving
            // an old WAL behind would apply yesterday's pages on top of the
            // restored database. The swap is two renames and no delete: the
            // live directory is moved to `old` first, and it is removed only
            // once the restored one is in place and complete. A rename that
            // fails in between is put back, so the failure mode stays "nothing
            // happened" — deleting the live database first cannot promise that.
            dbDir.parentFile?.mkdirs()
            val old = File(dbDir.parentFile, "${dbDir.name}.restore-old")
            val hadLive = dbDir.isDirectory
            if (hadLive && !dbDir.renameTo(old)) {
                throw IOException("could not move the live database aside")
            }
            if (!staging.renameTo(dbDir) || !dbDir.isDirectory) {
                // The staging copy could not take the place. Put the live
                // database back: a restore that fails has to leave the previous
                // database exactly where it was.
                if (hadLive && !old.renameTo(dbDir)) {
                    // Nothing was deleted — the live database is safe in `old` —
                    // but the operator must be told where it went.
                    throw IOException("restore failed, the live database is in ${old.path}")
                }
                throw IOException("could not move the restored database into place")
            }
            old.deleteRecursively()
            return Result.Restored
        } catch (e: Exception) {
            // Best effort: the staging directory is this run's own, and the live
            // database was never deleted — it is either untouched or back in
            // place.
            staging.deleteRecursively()
            return Result.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * True when this file opens with [prefix] - one short read, no parse.
     *
     * The read loop rather than `readNBytes`: that is a Java 9 default method
     * the app's minSdk does not guarantee, and a short read must still answer
     * "not a database" rather than throw.
     */
    private fun File.beginsWith(prefix: ByteArray): Boolean {
        val head = ByteArray(prefix.size)
        var read = 0
        inputStream().use { input ->
            while (read < head.size) {
                val n = input.read(head, read, head.size - read)
                if (n < 0) break
                read += n
            }
        }
        return read == head.size && head.contentEquals(prefix)
    }
}
