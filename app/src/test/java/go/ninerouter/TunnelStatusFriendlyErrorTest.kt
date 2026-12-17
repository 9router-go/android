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
 * What the tunnel card says about a status the gateway did not answer cleanly.
 *
 * `friendlyError` used to recover the verdict by substring-matching the raw
 * error ("connect", "timed out"), which answers "the gateway did not answer
 * in time" about a gateway that answered and refused: a 502 whose reason
 * mentions connecting is the gateway's own words, not a connectivity guess,
 * and the fix it points the operator at (restart, wait) is not the fix the
 * gateway asked for. The call's own outcome is carried into [TunnelStatus]
 * instead, so the sentence is read off the outcome and never guessed from
 * the text.
 *
 * The state half is pinned too: a `reconnecting` tunnel is running, but the
 * address it is serving is the one being replaced, so `live` must not claim
 * reachability for it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TunnelStatusFriendlyErrorTest {

    private fun status(body: String): TunnelStatus =
        TunnelStatus.from(JSONObject(body))

    /**
     * The gateway's own words for a connector that is up but re-keying: it is
     * `running`, and it is not the tunnel being served.
     */
    @Test
    fun `a reconnecting tunnel runs without being live`() {
        val s = status("""{"tunnel":{"running":true,"state":"reconnecting","reconnecting":true}}""")

        assertFalse(
            "a tunnel re-establishing its address is not the one being served",
            s.live,
        )
        assertTrue(s.running)
        assertEquals("reconnecting", s.state)
        assertTrue(s.reconnecting)
        assertEquals("a status with no error says nothing", "", s.friendlyError)
    }

    /**
     * A refusal is the gateway's answer, even when its words mention
     * connecting — the guess would have sent the operator to wait for a
     * gateway that had already answered.
     */
    @Test
    fun `a refused status keeps the gateway's own words`() {
        val words = "could not connect to the origin"
        val s = TunnelStatus(
            error = words,
            failure = ApiClient.Result.Refused(502, words),
        )

        assertEquals(words, s.friendlyError)
        val failure = s.failure
        assertTrue("the refusal is carried, not re-encoded", failure is ApiClient.Result.Refused)
        assertEquals(502, (failure as ApiClient.Result.Refused).code)
    }

    /**
     * A stale CLI token is not a login problem and must never read as one.
     */
    @Test
    fun `an unauthorized read names the token, not a login`() {
        val s = TunnelStatus(failure = ApiClient.Result.Unauthorized)

        assertEquals(TunnelStatus.TOKEN_REJECTED, s.friendlyError)
        assertFalse(
            "a stale token is not a dashboard login: ${s.friendlyError}",
            s.friendlyError.contains("login", ignoreCase = true),
        )
    }

    /**
     * Nothing answered on the port: the one sentence that fits, drawn from
     * the outcome rather than from matching the reason's wording.
     */
    @Test
    fun `an unreachable read is a start-up wait`() {
        val s = TunnelStatus(
            error = "failed to connect to /127.0.0.1:8080",
            failure = ApiClient.Result.Unreachable("failed to connect to /127.0.0.1:8080"),
        )

        assertEquals(TunnelStatus.UNREACHABLE, s.friendlyError)
    }

    /**
     * The gateway answered with something that is not JSON: its reason is
     * the only useful thing on the screen, so it travels unchanged.
     */
    @Test
    fun `an unreadable body keeps its reason`() {
        val reason = "the body was not a JSON object"
        val s = TunnelStatus(
            error = reason,
            failure = ApiClient.Result.Unreadable(reason),
        )

        assertEquals(reason, s.friendlyError)
    }
}