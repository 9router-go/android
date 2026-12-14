package go.ninerouter.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the gateway's tunnel status route actually answers, and what the card
 * must say about it.
 *
 * The gateway's `state` field names the stage the connector is in — `off`,
 * `error`, `connecting`, `connected` (`internal/tunnel/manager_status.go`),
 * with `reconnecting` alongside it. A connector whose process is up but whose
 * address does not yet answer is `connecting`: the endpoint is unreachable, so
 * the card claiming "Running — reachable from the internet" sends the operator
 * to debug a client that was never broken. These pin the rule: only a
 * connected tunnel is live.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TunnelStatusTest {

    private fun status(body: String): TunnelStatus =
        TunnelStatus.from(JSONObject(body))

    @Test
    fun `a connected tunnel is live`() {
        val s = status(
            """
            {"tunnel":{"enabled":true,"running":true,"state":"connected",
                       "settingsEnabled":true,"tunnelUrl":"https://r-abc.us"}}
            """,
        )

        assertTrue("a connected tunnel is reachable", s.live)
    }

    @Test
    fun `a connecting tunnel is not live`() {
        val s = status(
            """
            {"tunnel":{"enabled":true,"running":true,"state":"connecting",
                       "settingsEnabled":true,"tunnelUrl":""}}
            """,
        )

        assertFalse(
            "a connector that is still connecting is not reachable yet",
            s.live,
        )
    }

    @Test
    fun `a reconnecting tunnel is not live`() {
        val s = status(
            """
            {"tunnel":{"enabled":true,"running":true,"state":"connected",
                       "reconnecting":true,"settingsEnabled":true,
                       "tunnelUrl":"https://r-abc.us"}}
            """,
        )

        assertFalse(
            "a tunnel re-establishing its address is not the one being served",
            s.live,
        )
    }

    @Test
    fun `a dead connector with the settings switch on reads as off`() {
        val s = status(
            """
            {"tunnel":{"enabled":true,"running":false,"state":"error",
                       "settingsEnabled":true,"tunnelUrl":""}}
            """,
        )

        assertFalse("a connector with no process is not live", s.live)
    }

    @Test
    fun `the gateway state is carried through`() {
        val s = status(
            """
            {"tunnel":{"enabled":true,"running":true,"state":"connecting",
                       "reconnecting":false,"settingsEnabled":true,
                       "tunnelUrl":"https://r-abc.us"}}
            """,
        )

        assertEquals("connecting", s.state)
        assertFalse(s.reconnecting)
        assertTrue("the settings switch is reported", s.settingsEnabled)
    }
}