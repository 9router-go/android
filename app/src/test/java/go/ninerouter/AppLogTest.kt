package go.ninerouter.app

import go.ninerouter.app.AppLog.MAX_BYTES
import java.io.File
import org.junit.After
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

    private companion object {
        const val TAG = "pad"

        /** One line's fixed width: the stamp and the level never change shape. */
        const val LINE_BYTES = 64L

        /**
         * The body that pads a line to [LINE_BYTES]: stamp (19) + space +
         * level (3) + space + `[pad]` (5) + space + body + newline.
         */
        val BODY: String = "p".repeat((LINE_BYTES - 31).toInt())
    }
}