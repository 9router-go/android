package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The count headlines agree with their number.
 *
 * The count lines printed the plural noun unconditionally, so the app read
 * "1 pools" and "1 keys" — and the two audit lines spelled the grammar
 * around it with "break(s)" and "field(s)" instead. In ru, pl and ar those
 * forms are unreachable-wrong, so the count lines are <plurals> now and the
 * singular is what a one sees. This pins the forms a phone actually draws.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CountsPluralsTest {

    private val res = RuntimeEnvironment.getApplication().resources

    @Test
    fun `one pool reads one pool and two read two pools`() {
        assertEquals("1 pool", res.getQuantityString(R.plurals.proxy_pools_count, 1, 1))
        assertEquals("2 pools", res.getQuantityString(R.plurals.proxy_pools_count, 2, 2))
    }

    @Test
    fun `one api key reads one key and two read two keys`() {
        assertEquals("1 key", res.getQuantityString(R.plurals.api_keys_count, 1, 1))
        assertEquals("2 keys", res.getQuantityString(R.plurals.api_keys_count, 2, 2))
    }

    @Test
    fun `the audit verify lines drop the parens s`() {
        assertEquals(
            "Chain broken: 1 break — clock skew",
            res.getQuantityString(R.plurals.audit_verify_broken, 1, 1, "clock skew"),
        )
        assertEquals(
            "Chain broken: 3 breaks — clock skew",
            res.getQuantityString(R.plurals.audit_verify_broken, 3, 3, "clock skew"),
        )
    }

    @Test
    fun `the discard message drops the parens s`() {
        assertEquals(
            "Every field edited since the last save goes back to what the dashboard has now. 1 field will be lost.",
            res.getQuantityString(R.plurals.ds_discard_message, 1, 1),
        )
        assertEquals(
            "Every field edited since the last save goes back to what the dashboard has now. 2 fields will be lost.",
            res.getQuantityString(R.plurals.ds_discard_message, 2, 2),
        )
    }

    @Test
    fun `the row and summary lines key their noun on the count they carry`() {
        assertEquals(
            "fast · 1 model",
            res.getQuantityString(R.plurals.combos_row_format, 1, "fast", 1),
        )
        assertEquals(
            "fast · 2 models",
            res.getQuantityString(R.plurals.combos_row_format, 2, "fast", 2),
        )
        assertEquals(
            "1 entry · 42 tokens saved",
            res.getQuantityString(R.plurals.cache_summary, 1, 1, 42),
        )
        assertEquals(
            "7 entries · 42 tokens saved",
            res.getQuantityString(R.plurals.cache_summary, 7, 7, 42),
        )
    }
}