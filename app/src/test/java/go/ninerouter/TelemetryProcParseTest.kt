package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The `/proc` field parsing behind the telemetry rows, as pure functions over
 * the line text.
 *
 * The formatting is locale-pinned elsewhere; this pins the arithmetic. RSS is
 * the second `statm` field times the kernel's page size, and the CPU figure is
 * `utime + stime` in clock ticks - read past a `comm` field that may contain
 * spaces - divided by the kernel's tick rate. A wrong field index or divisor
 * draws a figure that looks plausible and is off by a factor of four, on the
 * row an operator uses to decide whether the gateway is thrashing. The page
 * size and tick rate are read from the kernel, never assumed.
 *
 * The parse functions are pure over their line text, so the fixed-line cases
 * need no process to measure.
 */
class TelemetryProcParseTest {

    @Test
    fun `rss for a fixed statm line is the resident field times the page size`() {
        // "total resident shared text lib data dt": the second field is the
        // resident set in pages.
        assertEquals(
            2097152L,
            TelemetrySection.statmRssBytes("4096 512 256 4 0 128 0", 4096L),
        )
        // The multiply is the page size's, not a baked 4096: a 16K-page
        // kernel asks the same line and gets four times the bytes.
        assertEquals(
            8388608L,
            TelemetrySection.statmRssBytes("4096 512 256 4 0 128 0", 16384L),
        )
        // Whitespace around the line is trimmed, as the poller sees it.
        assertEquals(
            4194304L,
            TelemetrySection.statmRssBytes("  2048 1024\n", 4096L),
        )
    }

    @Test
    fun `a statm line with no readable resident field yields null, not a zero`() {
        assertNull(TelemetrySection.statmRssBytes("4096", 4096L))
        assertNull(TelemetrySection.statmRssBytes("4096 resident", 4096L))
        assertNull(TelemetrySection.statmRssBytes("", 4096L))
    }

    @Test
    fun `cpu ticks are read past a comm that contains spaces`() {
        // The kernel prints the command in parentheses, and it may contain
        // spaces; every field after the closing paren is indexed from state.
        val line = "1234 (9router go gateway) S 1 0 0 0 -1 4194560 100 0 5 0 250 120 0 0 20 0 1 0 100 200"

        assertEquals(
            250L to 120L,
            TelemetrySection.statCpuTicks(line),
        )
    }

    @Test
    fun `a stat line with no closing paren or too few fields yields null`() {
        // No comm at all: the anchor finds no parenthesis and there is no
        // field set to index.
        assertNull(TelemetrySection.statCpuTicks("1234 S 1 0 0 0 -1 100 5 0 1 2 3 4"))
        // A comm and fewer fields than utime and stime sit at.
        assertNull(TelemetrySection.statCpuTicks("1234 (go) S 1 2 3"))
        // Twelve fields past the paren: stime is missing.
        assertNull(TelemetrySection.statCpuTicks("1234 (go) S 1 2 3 4 5 6 7 8 9 10 utime"))
        assertNull(TelemetrySection.statCpuTicks(""))
    }

    @Test
    fun `the kernel constants are positive and fall back to the documented values`() {
        // `Os.sysconf` is a native call the unit-test environment does not
        // supply, so these are the fallbacks a fixed-line fixture divides
        // by: a wrong page size draws the RSS off by a factor of four and a
        // wrong tick rate the CPU row with it.
        assertEquals(4096L, TelemetrySection.PAGE_SIZE)
        assertEquals(100L, TelemetrySection.CLK_TCK)
    }
}