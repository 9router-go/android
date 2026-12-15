package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * What the dashboard may load from a URL the app remembered.
 *
 * [DashboardFragment] keeps the last address the dashboard was on so a
 * reopen returns to the page the operator left. That memory is only valid
 * for the gateway it was read from: SettingsFragment writes a new port and
 * restarts the gateway on it, and the remembered address still carries the
 * dead port, so the next open loads it, paints the error view, and Retry
 * re-reads the same stale URL - the operator is bounced to a port nothing
 * listens on for the life of the process.
 *
 * The rule is the origin rule [allowsNavigation] already spells for
 * navigations the page starts: the remembered address loads only when it is
 * on the current origin, and the current base URL loads otherwise. The pure
 * decision is what a JVM test pins; the fragment owns the prefs.
 */
class RememberedTargetTest {

    private val base = "http://127.0.0.1:20130/"

    @Test
    fun `a remembered url on the current origin loads`() {
        assertEquals(
            "http://127.0.0.1:20130/settings",
            rememberedTarget("http://127.0.0.1:20130/settings", base),
        )
        assertEquals(
            "http://127.0.0.1:20130/agents?tab=1",
            rememberedTarget("http://127.0.0.1:20130/agents?tab=1", base),
        )
    }

    @Test
    fun `a remembered url on a dead port resolves to the base`() {
        // The port changed under the memory: the gateway was restarted on
        // 20130 and the remembered address still names the old listener.
        assertEquals(
            base,
            rememberedTarget("http://127.0.0.1:20557/settings", base),
        )
    }

    @Test
    fun `a foreign remembered url resolves to the base`() {
        assertEquals(base, rememberedTarget("http://evil.example/", base))
        assertEquals(base, rememberedTarget("https://www.example.com/login", base))
    }

    @Test
    fun `no memory loads the base`() {
        assertEquals(base, rememberedTarget(null, base))
    }
}