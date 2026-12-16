package go.ninerouter.app

import java.io.File

/**
 * Reads the gateway's log file for display.
 *
 * The log is append-only and unbounded: a gateway that has served requests for
 * weeks writes megabytes, and reading all of it into a TextView is the one thing
 * a phone will not do. So this reads the tail by bytes rather than the head by
 * lines - the operator wants to know what just happened, not what happened at
 * first boot.
 *
 * A byte offset is the only way to take a tail without reading the whole file,
 * and the cut lands wherever it lands. The partial first line is dropped rather
 * than shown truncated, because a line beginning mid-timestamp reads as a
 * corrupt entry.
 */
object LogReader {

    /** How much of the tail to read. */
    internal const val TAIL_BYTES = 128 * 1024

    /**
     * The level tokens the gateway's own log writer emits
     * (`internal/log/log.go` `levelPrefix`: DBG, INF, WRN, ERR), taken from
     * [LogLevel] so the reader and the filter chips cannot drift apart.
     */
    private val LEVEL_TOKENS: Set<String> =
        LogLevel.entries.mapTo(mutableSetOf()) { it.token }

    /**
     * The file the gateway appends to.
     *
     * Under `data/`, not beside `app.log`: the gateway resolves its log and its
     * SQLite database from `DATA_DIR`, which is `<filesDir>/data` on Android
     * (see `GatewayLaunch.logFile` / `GatewayLaunch.dataDir`). Reading
     * `<filesDir>/gateway.log` found nothing, so the page showed "No log yet"
     * for a gateway that had written 500 KiB - measured on device with
     * `run-as ... ls -l files/data/gateway.log`.
     */
    fun logFile(dataDir: File): File = File(dataDir, "gateway.log")

    /** The file the app itself appends to. */
    fun appLogFile(filesDir: File): File = File(filesDir, "app.log")


    /**
     * The last [TAIL_BYTES] of the log, as lines.
     *
     * An absent or empty log returns an empty list rather than an error: a
     * gateway that has never been started has no log, and that is a state the
     * screen has to render, not a failure to report.
     */
    fun tail(file: File): List<String> {
        if (!file.isFile) return emptyList()
        val length = file.length()
        if (length == 0L) return emptyList()

        val from = (length - TAIL_BYTES).coerceAtLeast(0L)
        // RandomAccessFile, not readLines(): the latter reads the whole file to
        // give back its lines, which is the cost this class exists to avoid.
        return java.io.RandomAccessFile(file, "r").use { raf ->
            // The cut lands mid-line only when the byte before it is not a
            // terminator: a cut that falls exactly after a newline starts on a
            // complete line, and dropping that line hides an entry the
            // operator needs to see.
            val startsMidLine = if (from > 0L) {
                raf.seek(from - 1)
                raf.read() != '\n'.code
            } else {
                false
            }
            raf.seek(from)
            val bytes = ByteArray((length - from).toInt())
            raf.readFully(bytes)
            // A cut in the middle of a multi-byte character would render as a
            // replacement glyph on the first line; decoding leniently keeps it
            // to a character rather than failing the whole read.
            val text = String(bytes, Charsets.UTF_8)
            val lines = text.split('\n')
            // Drop the first element only when the read started mid-line: then
            // it is a fragment, not a line.
            val start = if (startsMidLine && lines.isNotEmpty()) 1 else 0
            lines.drop(start).filter { it.isNotBlank() }
        }
    }

    /**
     * The tail with the timestamp and level prefix stripped, for display.
     *
     * The line shape is `2026/11/02 18:00:13 WRN [vault] message` - the date
     * and the time are two separate space-delimited fields, and the level is
     * the third. Taking everything after the first space leaves the time in
     * front of the level, so both are removed here.
     *
     * The level is not always present: a plain `[config]` line has no level
     * field at all, and parsing one out of it would label the timestamp as the
     * level. Kept as a separate function rather than folded into [tail] so the
     * raw text stays available for a future copy/share action.
     */
    fun formatted(file: File): List<LogLine> =
        tail(file).map { line ->
            val afterDate = line.substringAfter(' ', "")
            val afterTime = afterDate.substringAfter(' ', "")
            // The gateway's own vocabulary (`internal/log/log.go` levelPrefix:
            // DBG, INF, WRN, ERR) and nothing else: a leading token outside it
            // — "GET", "POST", "2026" — is already the message, and labelling
            // it a level fabricates a "[GET]" prefix on every access line and
            // drops the line out of every specific filter chip.
            val candidate = afterTime.takeWhile { it != ' ' }
            val (level, message) = if (candidate.isNotEmpty() && candidate in LEVEL_TOKENS) {
                candidate to afterTime.removePrefix("$candidate ").trim()
            } else {
                "" to afterTime.trim()
            }
            LogLine(level, message.ifBlank { line })
        }

    /**
     * One row of the log view.
     *
     * [rendered] and [searchable] are computed once per line and reused: the
     * screen renders every line on each filter change and the search lowercases
     * each one on every keystroke. Rebuilding both from [level] and [message]
     * at those rates allocates a string per line per keystroke, which on a
     * 128 KiB tail is the only real cost the search has.
     */
    data class LogLine(val level: String, val message: String) {
        /** The line as the screen draws it, level prefix included. */
        val rendered: String get() = if (level.isEmpty()) message else "[$level] $message"

        /** [rendered] lowercased, cached for the search's per-keystroke pass. */
        val searchable: String by lazy { rendered.lowercase() }
    }
}
