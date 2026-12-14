package go.ninerouter.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the body the app PUTs to `PUT /api/keys/{id}` when the operator edits
 * one key's token ceiling.
 *
 * The gateway's write is a partial merge per field
 * (`internal/handlers/dashboard/apikeys_policy.go`), so a field the app sends
 * that the operator never touched is a field the app overwrote. The budget
 * period is that field: editing the ceiling of a daily or weekly key must not
 * convert its window to monthly, and the window is what makes the ceiling
 * mean anything at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiKeyBudgetBodyTest {

    /** The ceiling the operator typed is the one field the body carries. */
    @Test
    fun `the budget body carries the ceiling`() {
        assertEquals(1_000_000L, budgetBody(1_000_000L).optLong("limitTokens"))
    }

    /**
     * A blanked field is the "disable this axis" value the dashboard sends,
     * not a reset to drop: 0 must survive into the body rather than read as
     * absent, which the gateway would answer 400 on.
     */
    @Test
    fun `a zero ceiling is still sent`() {
        val body = budgetBody(0)
        assertEquals(0L, body.optLong("limitTokens"))
        assertFalse(body.has("budgetPeriod"))
    }

    /**
     * The regression: the body must not name a period at all, so a key the
     * operator set to daily keeps its window.
     */
    @Test
    fun `the budget body does not name a period`() {
        val body = budgetBody(500_000L)
        assertFalse(
            "the budget body must not carry a budgetPeriod; it rewrites the key's window",
            body.has("budgetPeriod"),
        )
        assertEquals(500_000L, body.optLong("limitTokens"))
    }

    /**
     * The body is the whole PUT payload: nothing else rides along, because
     * every other field is one the operator did not open this dialog to
     * change.
     */
    @Test
    fun `the budget body is exactly one field`() {
        val body = budgetBody(2_000L)
        assertEquals(JSONObject("""{"limitTokens":2000}""").toString(), body.toString())
    }
}