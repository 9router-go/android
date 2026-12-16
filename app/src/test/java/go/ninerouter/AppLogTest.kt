package go.ninerouter.app

import go.ninerouter.app.AppLog.MAX_BYTES
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The app log's cap: what a full file costs to write.
 *
 * The mirror keeps `app.log` under [AppLog.MAX_BYTES] by dropping the front,
 * and the app logs on every failed request - so a full log is the state the
 * app lives in, not an edge case. A trim that keeps exactly the cap leaves
 * length == MAX_BYTES afterwards, which makes the very next append over the
 * cap again: every line then costs a 512KB read, a 512KB write and a
 * setLength. The low-water mark (keep half the cap) is what makes that a
 * per-256KB cost, and this is the test that counts it.
 *
 * A trim is observed through the file's length, because a trim is the only
 * thing that ever shrinks it and it always shrinks it: keep < length holds
 * whenever length > MAX_BYTES.
 *
 * The other face of the trim is where a trimmed file restarts: the cut is
 * taken at a line boundary, so the surviving first line keeps its timestamp,
 * level and multi-byte characters whole. The lines below are 64 bytes with an
 * em-dash run at a fixed offset, so the cut falls inside a multi-byte
 * character: those assertions fail on the byte-offset cut under either keep
 * formula.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppLogTest {

    private val file: File get() = AppLog.logFile(RuntimeEnvironment.getApplication().filesDir)

    @Before
    fun pointTheLogAtThisTestsFile() {
        AppLog.install(RuntimeEnvironment.getApplication().filesDir)
        file.delete()
    }

    @After
    fun forgetTheFile() {
        file.delete()
    }

    @Test
    fun `a full log is trimmed once per half cap, not once per line`() {
        var writes = 0
        var rewrites = 0
        var trims = 0
        var previous = file.length()
        // A full cap worth of lines and then some, which is the steady state:
        // past the first crossing the exact-cap trim rewrites the file inside
        // every one of these writes.
        val lines = MAX_BYTES / LINE_BYTES + 1800
        while (writes < lines) {
            AppLog.i(TAG, BODY)
            writes++
            val length = file.length()
            // The append and its trim happen inside one write, so the length
            // is read after both: a write that leaves it exactly where it was
            // is a full-cap copy undone by nothing — the per-line rewrite.
            // A shrink, on the other hand, is the low-water mark's trim.
            when {
                length == previous -> rewrites++
                length < previous -> trims++
            }
            previous = length
        }

        assertTrue(
            "$rewrites of $writes writes rewrote the whole cap and changed nothing; " +
                "the low-water mark allows a copy once per ${(MAX_BYTES / 2) / LINE_BYTES} writes",
            rewrites < writes / 100,
        )
        assertTrue(
            "the cap must still be trimmed, and rarely: $trims trims for $writes writes",
            trims in 1..4,
        )
        assertTrue(
            "the log must stay at its cap, got ${file.length()} over $MAX_BYTES",
            file.length() <= MAX_BYTES,
        )
    }

    @Test
    fun `a trimmed log restarts at a line boundary and decodes whole`() {
        // Just under a cap worth of 64-byte lines, then one long multi-byte
        // line whose append pushes the file past the cap and fires the trim.
        file.writeBytes(ByteArray((LINES * LINE_BYTES).toInt()) { index ->
            LINE_TEMPLATE[index % LINE_BYTES.toInt()]
        })
        AppLog.i(TAG, DASH.repeat(89) + "x")

        val text = String(file.readBytes(), Charsets.UTF_8)
        val first = text.lineSequence().first()
        assertTrue(
            "the trimmed log starts mid-line, its first line reads: ${first.take(60)}",
            LINE_SHAPE.containsMatchIn(first),
        )
        assertTrue(
            "the trimmed log starts inside a multi-byte character",
            !text.contains('\uFFFD'),
        )
    }

    @Test
    fun `a cut with no line after it leaves the file alone`() {
        // One line with no newline anywhere near the cap: advancing to the
        // next 0x0A would leave nothing to keep, so the trim must not rewrite
        // the file empty.
        val message = "a line the trim cannot cut"
        file.writeBytes(ByteArray(MAX_BYTES) { 'x'.code.toByte() })
        val before = file.length()

        AppLog.i(TAG, message)

        // The file grew by the one appended line - stamp, level, tag and
        // message - and nothing was dropped from it.
        val line = 30 + message.length + 1
        assertEquals(
            "the trim must not rewrite a file whose cap cut has no line after it",
            before + line,
            file.length(),
        )
    }

    /**
     * Export and share send both logs, so both strings name both logs.
     *
     * `LogExport.sources` returns the gateway log and the app log together,
     * and a missing or empty one does not stop the other — the toast and the
     * share subject rode over a two-file capture naming one file, so an
     * operator looked at Downloads for a "gateway log" that was never going
     * to appear by that name.
     */
    @Test
    fun `export and share name both logs`() {
        val res = RuntimeEnvironment.getApplication().resources

        val export = res.getString(R.string.log_export_title).lowercase()
        check(export.contains("gateway") && export.contains("app")) {
            "the export toast must name both logs: $export"
        }
        val subject = res.getString(R.string.log_share_subject).lowercase()
        check(subject.contains("gateway") && subject.contains("app")) {
            "the share subject must name both logs: $subject"
        }
    }

    /**
     * Verbose never reaches the file.
     *
     * [AppLog.v] is documented forward-only, because logcat is the audience:
     * a verbose line written to the file lands at `DBG`, and the operator's
     * log is then polluted at a level that carries no information.
     */
    @Test
    fun `verbose appends no line to the file`() {
        val before = file.length()

        AppLog.v(TAG, "verbose line")

        assertEquals(
            "AppLog.v must forward to logcat only; app.log gained " +
                "${file.length() - before} bytes",
            before,
            file.length(),
        )
    }

    private companion object {
        const val TAG = "pad"

        /** One line's fixed width: the stamp and the level never change shape. */
        const val LINE_BYTES = 64L

        /**
         * The body that pads a line to [LINE_BYTES]: stamp (19) + space +
         * level (3) + space + `[pad]` (5) + space + body + newline.
         */
        val BODY: String = "p".repeat((LINE_BYTES - 31).toInt())

        /** How many pre-filled lines to write: just under the cap. */
        val LINES = MAX_BYTES / LINE_BYTES - 2

        val DASH: String = "—"

        /**
         * The pre-filled line: stamp (19) + space + level (3) + space +
         * `[pad]` (5) + space + an em-dash run + newline, padded to
         * [LINE_BYTES]. The body is a multi-byte run, so a cut at any offset
         * past 30 falls inside a 3-byte character.
         */
        val LINE_TEMPLATE: ByteArray =
            ("2026/12/15 12:00:00 INF [pad] " + DASH.repeat(11) + "\n")
                .toByteArray(Charsets.UTF_8)

        /** The first line a whole log starts with. */
        val LINE_SHAPE = Regex("""\d{4}/\d{2}/\d{2} \d{2}:\d{2}:\d{2} (ERR|WRN|INF|DBG) \[""")
    }
}