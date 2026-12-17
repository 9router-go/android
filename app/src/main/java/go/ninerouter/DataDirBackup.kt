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
     * [restore] checks the archive's `data.sqlite` against it, but the magic
     * is not the check: entry names are not evidence either, and neither is
     * a magic-only read - an archive is not a 9router backup because of the
     * names it carries or the 16 bytes it opens with, which is what let a
     * renamed text file, a truncated export or a zero-length entry take the
     * place of the live database.
     */
    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1)

    /** The fixed-size header every SQLite database carries in its first page. */
    private const val HEADER_SIZE = 100

    /** The 32-byte header every SQLite write-ahead log opens with. */
    private const val WAL_HEADER_SIZE = 32

    /** The 24-byte header in front of every frame a WAL carries. */
    private const val WAL_FRAME_HEADER_SIZE = 24

    /**
     * How many bytes an entry that declares no size may write when there is
     * no live database to measure against - and the floor when there is one.
     *
     * A restore onto a fresh install has nothing to compare the entry to, so
     * refusing it would make a first restore impossible. A live database can
     * also be a stub (a test writes 16 bytes over one), while a legitimate
     * archive still carries a real one; measuring against the stub alone would
     * refuse the restore. The floor keeps both working.
     */
    private const val ENTRY_CAP_FLOOR = 1024L * 1024

    /**
     * An entry that declares no size may write eight times the larger of the
     * live database and the floor.
     *
     * A real backup restores to about the size of the database it replaces,
     * sidecars included, so a factor this wide costs a legitimate restore
     * nothing while an archive built to inflate past the space the phone has
     * fails while the entry is being read - before the swap, and with the live
     * database untouched.
     */
    private const val ENTRY_CAP_FACTOR = 8

    /**
     * The copy buffer for the bounded entry copy. */
    private const val COPY_CHUNK = 64 * 1024

    /**
     * An [OutputStream] that drops [close]:
     * [export] documents that the caller owns the stream, but `use` on the
     * zip wrapper closes whatever it wraps. The guard lets the zip still be
     * finished - the central directory written, the deflater's own buffers
     * flushed - without the handle the activity opened being closed under it.
     */
    private class NotClosingOut(private val delegate: OutputStream) : OutputStream() {
        override fun write(b: Int) = delegate.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)
        override fun flush() = delegate.flush()
        override fun close() = Unit
    }

    /**
     * An [InputStream] guard for [restore], the input side of the ownership
     * [export] documents: the zip wrapper's close reaches the guard, not the
     * stream the caller opened against its document Uri.
     */
    private class NotClosingIn(private val delegate: InputStream) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun close() = Unit
    }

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
            ZipOutputStream(NotClosingOut(out)).use { zip ->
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
        // Staging directories an interrupted run left behind. The catch below
        // deletes only this run's own staging, so without this prune the copy
        // a restore cut off by a force-stop had already written stays inside
        // the gateway's data directory and nothing ever removes it. This runs
        // before this run's staging name exists, so every match is a leftover.
        pruneStaging(dbDir)
        // A sibling, not a child of dbDir: the staging directory must survive the
        // replacement of dbDir itself, and a name the zip cannot influence.
        val staging = File(dbDir.parentFile, "${dbDir.name}.restore-${System.nanoTime()}")
        var moved = 0
        try {
            staging.mkdirs()
            ZipInputStream(NotClosingIn(input)).use { zip ->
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
                        // Bounded copy: an archive whose entry inflates past the
                        // bound fails here, before the swap, instead of filling
                        // /data and leaving every app on the phone without space.
                        val cap = entryCap(dbDir, entry.size)
                        val target = File(staging, entry.name)
                        target.outputStream().use { zip.copyBounded(it, cap, entry.name) }
                        moved++
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            // An archive is not a backup because of the names it carries, and
            // it is not one because of the 16 bytes it opens with either. The
            // header read is what keeps the promise this class documents: an
            // archive that is not a database - a renamed text file, a
            // truncated export, a zero-length entry - has to leave the live
            // one alone, and the name-or-magic checks swapped all three in.
            val restoredDb = File(staging, "data.sqlite")
            val dbPageSize = if (moved > 0 && restoredDb.isFile) restoredDb.databasePageSize() else null
            if (dbPageSize == null) {
                throw IOException("that file is not a 9router database backup")
            }
            // The -wal rides beside the database and is what the gateway
            // replays over it on open: a WAL that is not a WAL - another file
            // renamed in, or one cut mid-frame - would take the live frames
            // it held with it. The same refusal, before the swap.
            val restoredWal = File(staging, "data.sqlite-wal")
            if (restoredWal.isFile && !restoredWal.isPlausibleWal(dbPageSize)) {
                throw IOException("the archive's -wal is not a write-ahead log for this database")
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
                // Name the path: a leftover `restore-old` from a restore cut by
                // a force-stop makes every later rename fail, and a reason with
                // no file in it leaves the operator deleting directories at
                // random.
                throw IOException("could not move the live database aside; ${old.path} is in the way")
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
     * The page size of the self-consistent SQLite database this file carries,
     * or null when it is not one.
     *
     * The magic read proved the first 16 bytes and nothing else: a download
     * that stopped after the first page, or a copy truncated on the way out
     * of the phone, opens with the same magic and restored over the live
     * database as a "Restored". The page size and the in-header page count
     * are what make that visible - a database file is exactly
     * page-size × page-count bytes when those counts are valid, and
     * page-aligned when they are not.
     */
    private fun File.databasePageSize(): Int? {
        if (!beginsWith(SQLITE_MAGIC)) return null
        val header = ByteArray(HEADER_SIZE)
        var read = 0
        inputStream().use { input ->
            while (read < HEADER_SIZE) {
                val n = input.read(header, read, HEADER_SIZE - read)
                if (n < 0) break
                read += n
            }
        }
        if (read < HEADER_SIZE) return null
        val pageSize = be16(header, 16).let { if (it == 1) 65536 else it }
        if (pageSize < 512 || pageSize > 65536 || pageSize and (pageSize - 1) != 0) return null
        val pageCount = be32(header, 28)
        return if (be32(header, 24) == be32(header, 92) && pageCount > 0) {
            // The change counter matches version-valid-for, so the in-header
            // size is authoritative: a file shorter than it is truncated.
            if (length() == pageSize * pageCount) pageSize else null
        } else {
            // Legacy header, the count is not maintained: page alignment is
            // all that can be asked of it.
            if (length() >= pageSize && length() % pageSize == 0L) pageSize else null
        }
    }

    /**
     * True when this file is a plausible write-ahead log for a database whose
     * pages are [dbPageSize] bytes.
     *
     * [restore] held the archive's `data.sqlite` to a header read while the
     * `-wal` beside it was copied through unvalidated: any file renamed
     * `data.sqlite-wal`, or a log cut mid-frame, swapped in with the
     * database, and the gateway opened the pair against a log it cannot
     * apply - silently losing every frame the real log held. The checks are
     * the ones the WAL format guarantees about itself and nothing more: the
     * magic (0x377f0682/83, a pair that differs only in checksum byte
     * order), a page size that is a power of two matching the database's
     * own, and a length that is the header plus a whole number of frames.
     * An empty WAL is a checkpointed one and has nothing to apply.
     */
    private fun File.isPlausibleWal(dbPageSize: Int): Boolean {
        if (length() == 0L) return true
        val header = ByteArray(WAL_HEADER_SIZE)
        var read = 0
        inputStream().use { input ->
            while (read < WAL_HEADER_SIZE) {
                val n = input.read(header, read, WAL_HEADER_SIZE - read)
                if (n < 0) break
                read += n
            }
        }
        if (read < WAL_HEADER_SIZE) return false
        val magic = be32(header, 0)
        if (magic != 0x377F0682L && magic != 0x377F0683L) return false
        val pageSize = be32(header, 8)
        if (pageSize < 512 || pageSize > 65536 || pageSize and (pageSize - 1) != 0L) return false
        if (pageSize != dbPageSize.toLong()) return false
        return (length() - WAL_HEADER_SIZE) % (WAL_FRAME_HEADER_SIZE + pageSize) == 0L
    }

    /**
     * Deletes the staging directories older runs left beside [dbDir].
     *
     * Directories only, and never the `restore-old` aside slot: that name is
     * where the swap parks the live database, and after a rename it could not
     * put back, it holds the only copy of that database.
     */
    private fun pruneStaging(dbDir: File) {
        val parent = dbDir.parentFile ?: return
        val prefix = "${dbDir.name}.restore-"
        parent.listFiles { file ->
            file.isDirectory && file.name.startsWith(prefix) && file.name != "$prefix" + "old"
        }?.forEach { it.deleteRecursively() }
    }

    /**
     * The most bytes one archive entry may write here.
     *
     * An entry that declares its own size is held to exactly that: the
     * declaration is what the archive promises the entry is, and a first
     * restore of a database larger than any measured bound is legitimate.
     * [copyBounded] still fails an entry that writes past its declaration,
     * so a declaration is a bound, not a license. An entry whose size the
     * stream does not carry - a data-descriptor entry, which this class's
     * own export writes - is held to the measured bound: a real backup
     * restores to about the size of the database it replaces, so the entry
     * is measured against that database. The floor covers a restore onto a
     * fresh install, where there is no live database to measure against.
     */
    private fun entryCap(dbDir: File, declared: Long): Long {
        if (declared >= 0) return declared
        val live = File(dbDir, "data.sqlite")
        return maxOf(if (live.isFile) live.length() else 0L, ENTRY_CAP_FLOOR) * ENTRY_CAP_FACTOR
    }

    /**
     * Copies at most [cap] bytes of this entry into [out], and fails before more
     * is written when the entry is larger.
     *
     * `copyTo` has no bound: an archive whose entry inflates past the free space
     * fills /data before the truncation check gets to run, and the price is paid
     * by every other app on the phone. Stopping at [cap] puts the failure where
     * the archive is read, while the live database is still untouched.
     *
     * The one extra read is the whole test: the entry has more bytes after the
     * cap is spent, and a read of -1 means it ended exactly there.
     */
    private fun ZipInputStream.copyBounded(out: OutputStream, cap: Long, name: String) {
        val buf = ByteArray(COPY_CHUNK)
        var left = cap
        while (left > 0) {
            val n = read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) break
            out.write(buf, 0, n)
            left -= n
        }
        if (read() != -1) {
            throw IOException("archive entry '$name' is larger than the restore allows (cap $cap bytes)")
        }
    }

    internal fun be16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    internal fun be32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toInt() and 0xFF).toLong() shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF).toLong() shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF).toLong() shl 8) or
            (bytes[offset + 3].toInt() and 0xFF).toLong()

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
