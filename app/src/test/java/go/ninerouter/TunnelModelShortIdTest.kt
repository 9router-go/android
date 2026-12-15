package go.ninerouter.app

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The one fold `resolveShortId` makes, and the locale it makes it with.
 *
 * `lowercase()` with no locale folds with the *device default*, and on
 * Turkish (and Azerbaijani) that maps `I` to the dotless `ı` — a codepoint
 * outside the shortId charset [ org.ninerouter.app.TunnelModel.isValid ] allows.
 * The typed id is then rejected, a fresh random one is minted in its place, and
 * the buyer's stable public URL moves with no message and no way back.
 *
 * The fold is a charset operation, not a human one: it decides which DNS labels
 * and tunnel names are acceptable, and neither of those has a locale. So it is
 * pinned to `Locale.ROOT`, with the device's real locale switched to `tr-TR` to
 * make the difference observable.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TunnelModelShortIdTest {

    private lateinit var original: Locale

    @Before
    fun switchThePhoneToTurkish() {
        original = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
    }

    @After
    fun restoreThePhoneLocale() {
        Locale.setDefault(original)
    }

    @Test
    fun `a capital I id survives a Turkish phone`() {
        // The address a buyer was already given, typed with a capital I. A
        // minted replacement would move that address with no message.
        assertEquals("istanbul", TunnelModel.resolveShortId("rIstanbul"))
    }

    @Test
    fun `a lowercase id still resolves and sheds the drawn r`() {
        // The leading r is drawn on the dashboard, so an operator who types one
        // must not be stored with it — unchanged by the locale fix.
        assertEquals("buyer1", TunnelModel.resolveShortId("rbuyer1"))
    }

    @Test
    fun `an id outside the charset still draws a minted one`() {
        // The other half of the contract: the rejection itself, which is what
        // keeps an unusable label from being stored. Only the fold changed.
        val resolved = TunnelModel.resolveShortId("has space")
        assertEquals(TunnelModel.generateShortId().length, resolved.length)
        assertTrue("an invalid id must still draw a minted one, got $resolved", TunnelModel.isValid(resolved))
    }
}