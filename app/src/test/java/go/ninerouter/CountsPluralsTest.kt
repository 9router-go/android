package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun `the log filter counter has both quantities`() {
        // The noun keys on the total the counter names, so a one-line log reads
        // "1 of 1 line" while a filtered read of it reads "0 of 1 line".
        assertTrue(res.getQuantityString(R.plurals.log_filter_count, 1).contains("line"))
        assertFalse(res.getQuantityString(R.plurals.log_filter_count, 1).contains("lines"))
        assertEquals(
            "1 of 1 line",
            res.getQuantityString(R.plurals.log_filter_count, 1, 1, 1),
        )
        assertEquals(
            "3 of 10 lines",
            res.getQuantityString(R.plurals.log_filter_count, 10, 3, 10),
        )
    }

    @Test
    fun `each N-of-M counter has both quantities`() {
        assertEquals(
            "1 of 1 request",
            res.getQuantityString(R.plurals.request_details_count_page, 1, 1, 1),
        )
        assertEquals(
            "5 of 42 requests",
            res.getQuantityString(R.plurals.request_details_count_page, 42, 5, 42),
        )
        assertEquals(
            "1 of 1 match",
            res.getQuantityString(R.plurals.changelog_search_count, 1, 1, 1),
        )
        assertEquals(
            "3 of 7 matches",
            res.getQuantityString(R.plurals.changelog_search_count, 7, 3, 7),
        )
        assertEquals(
            "1 of 1 row shown",
            res.getQuantityString(R.plurals.data_dir_filter_count, 1, 1, 1),
        )
        assertEquals(
            "2 of 3 rows shown",
            res.getQuantityString(R.plurals.data_dir_filter_count, 3, 2, 3),
        )
    }

    @Test
    fun `the cache page counter has both quantities`() {
        assertEquals(
            "1 of 5 entry · 42 tokens saved",
            res.getQuantityString(R.plurals.cache_summary_page, 1, 1, 5, 42),
        )
        assertEquals(
            "2 of 5 entries · 42 tokens saved",
            res.getQuantityString(R.plurals.cache_summary_page, 2, 2, 5, 42),
        )
    }
}