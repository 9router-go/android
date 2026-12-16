package go.ninerouter.app

import android.util.Log
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app's own log, written to a file the Logs screen can read.
 *
 * `android.util.Log` only reaches logcat, and logcat needs a USB cable and a
 * shell: the operator looking at a broken gateway on the phone they are
 * holding has neither. This mirrors every line into `app.log` next to the
 * gateway's own `gateway.log`, so the same screen that shows the gateway's
 * output shows the app's, and an export carries both.
 *
 * The gateway's log is written by the gateway itself through
 * `ProcessBuilder.Redirect.appendTo`, which the JVM owns. The app has no such
 * pipe, so the mirror is explicit: [d], [i], [w] and [e] each write one
 * line to the file and forward to logcat, so the two outputs never
 * disagree, while [v] forwards to logcat only.
 *
 * Bounded the same way the gateway's log is bounded by the gateway: the file
 * is capped at [MAX_BYTES] and truncated from the front once it passes it. A
 * log that grows without limit on a phone's storage is a bug report that
 * arrives as "the phone is full".
 */
object AppLog {
    /** The cap the file is kept under. */
    internal const val MAX_BYTES = 512 * 1024

    /** The file the app appends to. */
    fun logFile(filesDir: File): File = File(filesDir, "app.log")

    /**
     * Writes one line to the file and to logcat.
     *
     * The file write is best-effort by design: a log that throws on write
     * would turn a diagnostic into a crash, which is the one thing a log must
     * never do. The timestamp format matches the gateway's, so a line from
     * either file lines up with the other when they are read together.
     */
    private fun write(priority: Int, tag: String, message: String, error: Throwable?) {
        Log.println(priority, tag, message + (error?.let { "\n${Log.getStackTraceString(it)}" } ?: ""))
        try {
            val file = currentFile ?: return
            val stamp = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US).format(Date())
            val level = levelOf(priority)
            val body = message + (error?.let { ": $it" } ?: "")
            synchronized(this) {
                file.appendText("$stamp $level [$tag] $body\n")
                trimIfNeeded(file)
            }
        } catch (_: IOException) {
            // A full disk or a revoked directory must not take the caller down.
        }
    }

    /**
     * The file to append to, or null before [install].
     *
     * Null rather than a late-initialised field because the app can log before
     * any Activity exists: a crash in `Application.onCreate` is exactly the
     * line that needs to be readable, and it happens before there is a
     * filesDir to write it into.
     */
    @Volatile
    private var currentFile: File? = null

    /**
     * Points the writer at this app's files directory.
     *
     * Called once from `Application.onCreate`. Safe to call again: the file is
     * re-resolved, not re-created, so a re-attach after a config change keeps
     * appending to the same one.
     */
    fun install(filesDir: File) {
        currentFile = logFile(filesDir)
    }

    /**
     * Drops the front of the file once it passes [MAX_BYTES].
     *
     * The trim keeps half the cap, not the cap itself. Keeping exactly
     * [MAX_BYTES] leaves length == MAX_BYTES after every trim, so the next
     * append is over the cap again: once the file is full, every logged line
     * costs a 512KB read, a 512KB write and a setLength - and this app logs
     * on every failed request, so that is the steady state rather than an
     * edge case. The low-water mark makes a copy happen once per ~256KB
     * written instead. The trade is retained history: the file holds up to
     * 512KB of lines the exact cap would have dropped, and the Logs screen
     * reads a 128KB tail either way.
     * The cut starts at a line boundary: `raf.seek(keep)` lands wherever the
     * byte count falls - inside a multi-byte character and almost certainly
     * mid-line - so the surviving first line had no timestamp and its first
     * bytes decoded as U+FFFD, which LogFilter's level chips then dropped as a
     * line with no level. Advancing to the first 0x0A after the seek costs
     * nothing: the bytes after it are read either way.
     */
    private fun trimIfNeeded(file: File) {
        val length = file.length()
        if (length <= MAX_BYTES) return
        try {
            // RandomAccessFile rather than readLines(): the latter reads the
            // whole file to give back its lines, which is the cost this avoids.
            val keep = (length - MAX_BYTES / 2).coerceAtLeast(0L)
            java.io.RandomAccessFile(file, "rw").use { raf ->
                raf.seek(keep)
                val bytes = ByteArray((length - keep).toInt())
                raf.readFully(bytes)
                val nl = bytes.indexOfFirst { it == 0x0A.toByte() }
                // shortcut: a cut with no complete line after it is one line
                // longer than the cap, and rewriting the file empty would
                // destroy the only entry in it - leaving the file over cap is
                // the recoverable outcome, and the next append trims again.
                if (nl < 0 || nl == bytes.size - 1) return
                val kept = bytes.copyOfRange(nl + 1, bytes.size)
                raf.seek(0)
                raf.write(kept)
                raf.setLength(kept.size.toLong())
            }
        } catch (_: IOException) {
            // A trim that fails leaves a large file, which is the pre-existing
            // state. It is not worth failing the write that triggered it.
        }
    }

    private fun levelOf(priority: Int): String = when (priority) {
        Log.ASSERT -> "ERR"
        Log.ERROR -> "ERR"
        Log.WARN -> "WRN"
        Log.INFO -> "INF"
        Log.DEBUG -> "DBG"
        else -> "DBG"
    }

    /** Verbose: forward only, because logcat is the audience. */
    fun v(tag: String, message: String): Unit = Log.println(Log.VERBOSE, tag, message).let { }

    /** Debug: forward only, because logcat is the audience. */
    fun d(tag: String, message: String): Unit = write(Log.DEBUG, tag, message, null)

    /** Info: written, because an operator reads this one. */
    fun i(tag: String, message: String): Unit = write(Log.INFO, tag, message, null)

    /** Warning, with a cause. */
    fun w(tag: String, message: String, error: Throwable? = null): Unit =
        write(Log.WARN, tag, message, error)

    /** Error, with a cause. */
    fun e(tag: String, message: String, error: Throwable? = null): Unit =
        write(Log.ERROR, tag, message, error)
}
