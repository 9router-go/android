package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a tunnel-backup import is allowed to write into the destination's
 * safety switches.
 *
 * The two switches are the gateway's own tunnel gate: `tunnelSafetyGate`
 * (internal/handlers/dashboard/tunnel.go) refuses `POST /api/tunnel/enable`
 * unless `requireLogin` and `requireApiKey` are both on, and they are also
 * what keeps an exposed dashboard closed to the world. The import wrote the
 * backup's values verbatim — both keys, `false` included — so restoring a
 * backup whose `requireApiKey` was off turned a gateway's live key
 * requirement off, and the gateway then refused the very enable the import
 * had just issued. A backup is allowed to lift the gate, never to lower it.
 *
 * The decision lives in a pure function because the rule is about a value,
 * not about a screen: the import path itself needs a live section and a
 * settings store, and neither is reachable from the JVM.
 */
class TunnelImportGateTest {

    /** A parsed backup whose two safety switches read [requireLogin]/[requireApiKey]. */
    private fun backup(requireLogin: Boolean, requireApiKey: Boolean): TunnelBackup.Identity =
        TunnelBackup.Identity(
            version = 1,
            mode = "quick",
            requireLogin = requireLogin,
            requireApiKey = requireApiKey,
        )

    @Test
    fun `a backup that ran with the login gate on lifts only that gate`() {
        val gate = ReachabilitySection.importGateChanges(
            backup(requireLogin = true, requireApiKey = false),
        )
        assertEquals(mapOf("requireLogin" to true), gate)
    }

    /**
     * The defect: the old rule wrote both keys verbatim, so a backup carrying
     * `requireApiKey: false` wrote `false` over a live requirement.
     */
    @Test
    fun `an import never writes a switch the backup ran with off`() {
        val gate = ReachabilitySection.importGateChanges(
            backup(requireLogin = true, requireApiKey = false),
        )
        assertFalse("an import must not turn a safety switch off", gate.containsValue(false))
        assertFalse("requireApiKey was off on the source gateway", gate.containsKey("requireApiKey"))
    }

    @Test
    fun `a backup that ran with both gates on writes both`() {
        val gate = ReachabilitySection.importGateChanges(
            backup(requireLogin = true, requireApiKey = true),
        )
        assertEquals(mapOf("requireLogin" to true, "requireApiKey" to true), gate)
    }

    @Test
    fun `a backup that ran with neither gate on writes nothing`() {
        val gate = ReachabilitySection.importGateChanges(
            backup(requireLogin = false, requireApiKey = false),
        )
        assertTrue(gate.isEmpty())
    }
}