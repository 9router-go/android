package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The telemetry card's CPU percentage, pinned against the integer-division
 * scale it carried.
 *
 * `/proc/<pid>/stat` counts CPU in clock ticks, and the tick rate is the
 * kernel's `CLK_TCK` — 100 on the common Android kernels, 250 on some
 * userspace configurations, 1024 and higher on others. The percentage is
 * ticks per second of CPU, so the scale conversion has to survive whatever
 * `CLK_TCK` the device reports; the card's CPU row is the one place an
 * operator looks for a runaway loop, and a formula that answers 0.0% above
 * CLK_TCK 1000 hides exactly that.
 *
 * The function is pure so the scale rule is pinned without a process to
 * measure.
 */
class TelemetryCpuPercentTest {

    @Test
    fun `the percentage is exact at the scales it used to divide early`() {
        // 100 ticks at CLK_TCK 100 is one second of CPU in one second of
        // wall: one full core.
        assertEquals(100.0, cpuPercent(100, 100, 1000), 1e-9)
        // 250 ticks at CLK_TCK 250 is the same one second of CPU.
        assertEquals(100.0, cpuPercent(250, 250, 1000), 1e-9)
        // Half a core over the same wall time.
        assertEquals(50.0, cpuPercent(50, 100, 1000), 1e-9)
        // The issue's own example: 300 ticks at CLK_TCK 300 is one second of
        // CPU, where the Long-first division answered 90.0.
        assertEquals(100.0, cpuPercent(300, 300, 1000), 1e-9)
    }

    @Test
    fun `a scale above 1000 no longer collapses to zero`() {
        // The defect: `totalTicks * (1000L / 1024)` divides in Long first and
        // truncates to 0, so one busy tick reported 0.0%.
        assertTrue(
            "one tick on a 1024-tick kernel must report CPU, got ${cpuPercent(1, 1024, 1000)}",
            cpuPercent(1, 1024, 1000) > 0.0,
        )
        // And the scale itself still reads correctly: 1024 ticks is one full
        // core on that same kernel.
        assertEquals(100.0, cpuPercent(1024, 1024, 1000), 1e-9)
    }

    @Test
    fun `an idle process reads zero, not a rounding artefact`() {
        assertEquals(0.0, cpuPercent(0, 100, 1000), 1e-9)
        assertEquals(0.0, cpuPercent(0, 1024, 1000), 1e-9)
    }
}