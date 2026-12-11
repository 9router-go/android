package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The typed-id normalisation, pinned against the rule its own doc states: a
 * *single* leading `r` is trimmed, because the dashboard draws its own `r`
 * in front of the field and an operator who types one would otherwise be
 * stored as `rajaja` and served `rrajaja.abc-tunnel.us`.
 *
 * The strip was a `while` loop, so an id carrying two or more leading r's was
 * trimmed down to a *different* identity: `rrbuyer` came back as `buyer`, and
 * the public address the worker routes (`r` + shortId) moved from
 * `rrrbuyer.abc-tunnel.us` to `rbuyer.abc-tunnel.us` — a buyer's saved address
 * re-pointed at another tunnel, silently.
 */
class TunnelShortIdTest {

    @Test
    fun `a single leading r is the whole trim`() {
        // The documented case: the operator typed the r the field already draws.
        assertEquals("ajaja", TunnelModel.resolveShortId("rajaja"))
    }

    @Test
    fun `more than one leading r keeps all but the first`() {
        // The loop under test trimmed every r, so this came back as "buyer".
        assertEquals("rbuyer", TunnelModel.resolveShortId("rrbuyer"))
        assertEquals("rxyz", TunnelModel.resolveShortId("rrxyz"))
        // A strip must stop at the length guard too: rrrr is not rr-free.
        assertEquals("rrr", TunnelModel.resolveShortId("rrrr"))
    }

    @Test
    fun `the typed id and the shipped address round-trip`() {
        // An operator typing the gateway's own address back (`rrbuyer`, the
        // drawn `r` plus a real id that starts with r) must land on the same
        // stored id, and the public URL it buys back must be the address they
        // copied - not the one-r-stripped `rbuyer.abc-tunnel.us`.
        val stored = TunnelModel.resolveShortId("rrbuyer")
        assertEquals("rbuyer", stored)
        assertEquals("https://rrbuyer.abc-tunnel.us", TunnelModel.publicUrlFor(stored))
    }

    @Test
    fun `an unusable id falls back to a minted one`() {
        val minted = TunnelModel.resolveShortId("-bad-")
        assertTrue("a rejected id must be replaced, not returned", TunnelModel.isValid(minted))
        assertNotEquals("-bad-", minted)
    }
}