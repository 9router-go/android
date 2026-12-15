package go.ninerouter.app

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Settings screen waits out a longer drain than the service's own stop
 * budget.
 *
 * `runDatabaseIo` stops the gateway and then waits for the port to stop
 * answering before it copies a database. The stop is a request: it goes out
 * after `teardownTunnels` (20s) plus the request's own
 * [GatewayStop.STOP_BUDGET_MS], and the port stays open until the gateway
 * finishes its own drain (0.5s pre-delay + 20s). A window shorter than that
 * budget expires while the child is still alive, and the export, the restore
 * or the merge then touch a SQLite file the gateway holds open - the
 * corruption the gate exists to prevent. The two numbers live in different
 * files, so the relation between them is pinned here rather than left to the
 * next edit of either one.
 */
class SettingsDrainWindowTest {

    @Test
    fun `the drain window outlasts the service stop budget`() {
        assertTrue(
            "the drain window ${SettingsFragment.DRAIN_WINDOW_MS}ms must exceed " +
                "the service's stop budget ${GatewayStop.STOP_BUDGET_MS}ms",
            SettingsFragment.DRAIN_WINDOW_MS > GatewayStop.STOP_BUDGET_MS,
        )
    }
}