package go.ninerouter.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Names, writes and hands out the two log files.
 *
 * Both logs go out together and both carry one timestamp, so a pair the
 * operator exported or shared is recognisably one capture:
 * `9router-go-logs-gateway-20261127-081500.txt` and
 * `9router-go-logs-app-20261127-081500.txt`.
 *
 * The timestamp is computed once and passed in, never per file: two calls to
 * `now()` a second apart would produce two names that a reader cannot pair up,
 * which defeats the point of exporting them together.
 */
object LogExport {

    /** The export file names, without a directory. */
    private const val PREFIX = "9router-go-logs"

    /** Directory under the app's cache that FileProvider is scoped to. */
    private const val SHARE_DIR = "log-export"

    /** One source log and the name it goes out under. */
    data class Source(val file: File, val name: String)

    /**
     * The stamp shared by both names: local time, sortable, no separators that
     * a filesystem or a chat app would rewrite.
     */
    fun timestamp(now: Date = Date()): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)

    /**
     * The two log files with their export names.
     *
     * Returned even when a file is absent or empty; the caller filters, so one
     * empty log does not stop the other from going out. That matters on a fresh
     * install, where app.log exists and gateway.log has not been written yet.
     */
    fun sources(context: android.content.Context, stamp: String): List<Source> = listOf(
        Source(LogReader.logFile(GatewayLaunch.dataDir(context)), "$PREFIX-gateway-$stamp.txt"),
        Source(LogReader.appLogFile(context.filesDir), "$PREFIX-app-$stamp.txt"),
    )

    /**
     * Copies [source] into the shared Downloads collection and returns the
     * name it was written as.
     *
     * MediaStore, not a raw path: from API 29 a write to Downloads through the
     * media store needs no storage permission, which is the only way to put a
     * file where the operator can find it without asking for one. `IS_PENDING`
     * keeps the row invisible until the copy finishes, so a Downloads listing
     * never shows a half-written log.
     */
    fun writeToDownloads(context: Context, source: Source): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, source.name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("the Downloads collection refused the insert")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                copyRedacted(source.file, out)
            } ?: error("the Downloads entry has no output stream")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            // Remove the pending row so a failed export does not leave an
            // invisible zero-byte entry behind for the next attempt to trip on.
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return source.name
    }

    /**
     * Copies [source] into the share cache and returns the content:// Uri.
     *
     * The copy exists because a share hands the receiver a URI it opens later,
     * after this process may have moved on; the provider grant is per-URI and
     * scoped to the log-export directory, so the original file is never
     * exposed. The copy also carries the export name, which is what the
     * receiver shows. The cache keeps just this export's pair: the copies
     * an earlier export wrote are deleted when a new one starts.
     */
    fun uriFor(context: Context, source: Source): Uri {
        val dir = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }
        pruneOlderExports(dir, source.name)
        val target = File(dir, source.name)
        target.outputStream().use { output -> copyRedacted(source.file, output) }
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            target,
        )
    }

    /**
     * Drops the copies an earlier export left in [dir].
     *
     * A handed-out content:// grant only needs the file it names while the
     * share is live, so a previous pair stops being needed the moment this
     * export replaces it. Only other stamps go: the second call of one
     * share must keep the file its first call already wrote.
     */
    private fun pruneOlderExports(dir: File, currentName: String) {
        val stamp = exportStamp(currentName)
        dir.listFiles()?.forEach { old ->
            if (old.isFile && exportStamp(old.name) != stamp) old.delete()
        }
    }

    /** The stamp embedded in an export name, e.g. `20261127-081500`. */
    private fun exportStamp(name: String): String =
        name.removePrefix("$PREFIX-").removeSuffix(".txt").substringAfter('-')

    /** True when this build can write to Downloads without a permission. */
    val downloadsWritable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /**
     * Streams [source] into [out] with every credential redacted.
     *
     * Line by line rather than read-all-then-write: a gateway log on a busy
     * box is megabytes, and the export runs on the UI thread's caller while
     * the operator waits. The log itself keeps the raw line - only the copy
     * that leaves the app is redacted.
     */
    private fun copyRedacted(source: File, out: java.io.OutputStream) {
        source.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                out.write((LogRedactor.redact(line) + "\n").toByteArray())
            }
        }
    }
}
