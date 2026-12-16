package go.ninerouter.app

import java.io.File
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
 * Covers reading the gateway's log for display.
 *
 * The properties that matter are the ones a phone depends on: a bounded read of
 * a large file, a tail rather than a head, and the fragment produced by cutting
 * mid-line being dropped rather than shown as a corrupt entry.
 *
 * Reads through `File` alone; it runs under Robolectric only so its fixtures
 * can live in the app's own cache instead of the host's temp directory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LogReaderTest {

    /** Every fresh files dir this class made, deleted in [tearDown]. */
    private val made = mutableListOf<File>()

    /**
     * A fresh files dir, with the `data/` child [LogReader.logFile] writes into.
     *
     * The extra mkdirs is not defensive: `logFile` resolves the gateway's log
     * under `data/` because that is where the gateway's own `DATA_DIR` points on
     * Android (see its doc comment), and a `filesDir` without that child leaves
     * `writeText` writing to a path whose parent does not exist - every test
     * that writes a log failed there with a FileNotFoundException instead of
     * testing the reader.
     */
    /**
     * A fresh files dir, with the `data/` child [LogReader.logFile] writes into
     * — under the app's own cache, not the host's `java.io.tmpdir`.
     *
     * The extra mkdirs is not defensive: `logFile` resolves the gateway's log
     * under `data/` because that is where the gateway's own `DATA_DIR` points on
     * Android (see its doc comment), and a `filesDir` without that child leaves
     * `writeText` writing to a path whose parent does not exist - every test
     * that writes a log failed there with a FileNotFoundException instead of
     * testing the reader.
     */
    private fun dir(tag: String): File =
        File(RuntimeEnvironment.getApplication().cacheDir, "logreader-$tag-${System.nanoTime()}")
            .apply { File(this, "data").mkdirs() }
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
        val fixture = dir("where")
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

    @Test
    fun `a missing log reads as empty rather than failing`() {
        // A gateway that has never started has no log. That is a state the screen
        // renders, not an error to report.
        assertTrue(LogReader.tail(LogReader.logFile(dir("missing"))).isEmpty())
    }

    @Test
    fun `an empty log reads as empty`() {
        val files = dir("empty")
        LogReader.logFile(files).writeText("")

        assertTrue(LogReader.tail(LogReader.logFile(files)).isEmpty())
    }

    @Test
    fun `a small log is read whole, in order`() {
        val files = dir("small")
        LogReader.logFile(files).writeText(
            "2026/11/02 18:00:13 [config] token savers — rtk=true\n" +
                "2026/11/02 18:00:14 [autoping] scheduler started\n",
        )

        val lines = LogReader.tail(LogReader.logFile(files))

        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith("rtk=true"))
        assertTrue(lines[1].endsWith("scheduler started"))
    }

    @Test
    fun `a large log is read from its tail, not its head`() {
        val files = dir("large")
        // Well past the 128 KiB cap, so the read has to start past the beginning.
        val sb = StringBuilder()
        for (i in 1..20000) {
            sb.append("2026/11/02 18:00:00 [config] filler line $i\n")
        }
        sb.append("2026/11/02 19:00:00 ERR the last line an operator needs\n")
        LogReader.logFile(files).writeText(sb.toString())

        val lines = LogReader.tail(LogReader.logFile(files))

        assertTrue("a capped read must not return the whole file", lines.size < 20001)
        // The point of a tail: the newest line is what the operator wants.
        assertTrue(
            "tail must include the newest line, last was ${lines.lastOrNull()}",
            lines.any { it.contains("the last line an operator needs") },
        )
        assertFalse("head lines must be dropped by a capped read", lines.any { it.contains("filler line 1\n") })
    }

    @Test
    fun `the fragment from cutting mid-line is dropped, not shown truncated`() {
        val files = dir("cut")
        val file = LogReader.logFile(files)
        // The second line is long enough that the byte cut lands inside it, so
        // a naive read returns a partial line as its first element.
        val long = "x".repeat(LogReader.TAIL_BYTES + 1000)
        file.writeText("short header line\n$long\nafter the cut\n")

        val lines = LogReader.tail(LogReader.logFile(files))

        assertTrue("the complete lines after the cut must survive", lines.any { it == "after the cut" })
        assertFalse(
            "no line may be the truncated head of the long line",
            lines.any { it.isNotEmpty() && it != "after the cut" && long.startsWith(it) && it.length < long.length },
        )
    }

    @Test
    fun `a cut that lands on a line boundary keeps that line whole`() {
        val files = dir("boundary")
        val file = LogReader.logFile(files)
        // The first line plus its terminator is exactly one tail window long,
        // so a file of two windows cuts at the second line's first byte: the
        // read starts on a complete line rather than inside one.
        val onTheBoundary = "s".repeat(LogReader.TAIL_BYTES - 1)
        file.writeText("f".repeat(LogReader.TAIL_BYTES - 1) + "\n" + onTheBoundary + "\n")

        val lines = LogReader.tail(file)

        assertTrue(
            "the line the cut lands on must survive, tail held ${lines.size} lines",
            lines.any { it == onTheBoundary },
        )
    }

    @Test
    fun `a formatted line separates level from message`() {
        val files = dir("format")
        LogReader.logFile(files).writeText(
            "2026/11/02 18:00:13 WRN [vault] no master key configured\n" +
                "2026/11/02 18:00:13 [config] token savers — rtk=true\n",
        )

        val formatted = LogReader.formatted(LogReader.logFile(files))

        assertEquals("WRN", formatted[0].level)
        assertTrue(formatted[0].message.contains("no master key"))
        assertTrue("the [config] tag is part of the message", formatted[1].message.contains("[config]"))
    }

    @Test
    fun `a line whose first word is a method is not a level`() {
        val files = dir("method")
        LogReader.logFile(files).writeText("2026/11/02 18:00:13 GET /api/v1/models 200\n")

        val formatted = LogReader.formatted(LogReader.logFile(files))

        assertEquals("a method word is not a level token", "", formatted[0].level)
        assertTrue("the line keeps its whole message", formatted[0].message.contains("GET /api/v1/models 200"))
        assertFalse("no bracket prefix is fabricated", formatted[0].rendered.startsWith("["))
    }

    @Test
    fun `a line without a level still renders its message`() {
        val files = dir("nolevel")
        // The gateway's own shape for a line that carries no level: date, time,
        // then straight into the [tag]. Parsing a level out of this would label
        // the tag as the level.
        LogReader.logFile(files).writeText("2026/11/02 18:00:13 [config] token savers\n")

        val formatted = LogReader.formatted(LogReader.logFile(files))

        assertEquals("a [config] line has no level field", "", formatted[0].level)
        assertTrue(formatted[0].message.contains("[config]"))
    }

    @After
    fun tearDown() {
        made.forEach { it.deleteRecursively() }
        made.clear()
    }
}
