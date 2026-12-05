package go.ninerouter.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The DNS answer check, on byte arrays.
 *
 * `DnsProxy.ask` used to return the first datagram the socket received. The
 * socket is unconnected and bound to an ephemeral port, so any process that
 * guesses the port can answer for the name the forwarder resolves — and
 * cloudflared would dial an address it chose. A valid resolver echoes the
 * transaction id and the question; the check is what makes an unauthenticated
 * packet answerable only by the resolver that was asked.
 */
class DnsAnswerMatchTest {

    /** id(2) + flags(2) + counts(8) + a minimal question. */
    private fun query(id: Int, question: ByteArray): ByteArray =
        byteArrayOf(
            (id shr 8).toByte(), id.toByte(),
            0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
        ) + question

    private val question = byteArrayOf(7, 'a'.code.toByte()) // a truncated label

    @Test
    fun `an answer echoing the id and question matches`() {
        val q = query(0x1234, question)
        val answer = q.copyOf()
        assertTrue(DnsProxy.dnsAnswerMatches(q, answer))
    }

    @Test
    fun `a response with a different id is not an answer`() {
        val q = query(0x1234, question)
        val spoof = q.copyOf().also { it[0] = 0x56; it[1] = 0x78.toByte() }
        assertFalse(DnsProxy.dnsAnswerMatches(q, spoof))
    }

    @Test
    fun `a response answering a different question is not an answer`() {
        val q = query(0x1234, question)
        val other = query(0x1234, byteArrayOf(7, 'b'.code.toByte()))
        assertFalse(DnsProxy.dnsAnswerMatches(q, other))
    }

    @Test
    fun `a truncated or empty response is not an answer`() {
        val q = query(0x1234, question)
        assertFalse(DnsProxy.dnsAnswerMatches(q, ByteArray(0)))
        assertFalse(DnsProxy.dnsAnswerMatches(q, q.copyOfRange(0, 4)))
    }
}