package go.ninerouter.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The address card's read gate.
 *
 * The poller calls `applyStatus` once a second, and the publisher rows change
 * only when a connector starts or stops — so an unconditional read was two
 * gateway requests per second for values that are almost always identical
 * (~120 requests a minute on a phone with Home open). The gate below is what
 * the file's 15 s comment always described; the call it replaces made that
 * comment dead.
 */
class HomeAddressReadGateTest {

    @Test
    fun `two ticks a second apart read once`() {
        assertFalse(shouldReadAddresses(nowMs = 1_000, lastReadMs = 500, force = false))
        // The second tick is where the spent requests were.
        assertFalse(shouldReadAddresses(nowMs = 2_000, lastReadMs = 500, force = false))
    }

    @Test
    fun `the interval elapsing reads once more`() {
        assertFalse(
            shouldReadAddresses(nowMs = 15_999, lastReadMs = 1_000, force = false),
        )
        assertTrue(shouldReadAddresses(nowMs = 16_000, lastReadMs = 1_000, force = false))
    }

    @Test
    fun `a config change forces a read inside the interval`() {
        // The rows show the configured host and port, so an operator's change
        // cannot wait for the window.
        assertTrue(shouldReadAddresses(nowMs = 600, lastReadMs = 500, force = true))
    }

    /**
     * The stopped→running edge, asserted as a transition rather than as the
     * force flag: the same `nowMs`/`lastReadMs` that sit inside the interval,
     * with only the running state differing. The gate used to take three
     * inputs, so the only way to express "the gateway just came up" was
     * `force = true` — the test for this edge read as a copy of the config
     * change above it and a regression in edge detection passed.
     *
     * Both halves are asserted: a gateway that never came up reads nothing
     * inside the interval, and one that just did reads at once. The first
     * half is what keeps a gate that always answers true from passing here.
     */
    @Test
    fun `the stopped-to-running edge forces a read`() {
        assertFalse(
            "a gateway that is still stopped must not spend the publisher reads",
            shouldReadAddresses(
                nowMs = 600,
                lastReadMs = 500,
                force = false,
                edge = false,
            ),
        )
        assertTrue(
            "a gateway that has just come up has never been read, and the " +
                "15 s window has not elapsed",
            shouldReadAddresses(
                nowMs = 600,
                lastReadMs = 500,
                force = false,
                edge = true,
            ),
        )
    }
}