package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The spend line under a key's name.
 *
 * The line is composed over the Usage page's own row type,, so the formatting rules are where a regression hides:
 * cost keeps four decimals under a dollar because per-key spend is usually
 * fractions of a cent, tokens compact at K and M because a month's traffic
 * reaches six figures, and the row must stay one line next to a mask.
 */
class ApiKeySpendLineTest {

    private fun spend(
        id: String = "k1",
        requests: Long = 12,
        prompt: Long = 1_000,
        completion: Long = 500,
        cached: Long = 2_500,
        cost: Double = 0.0421,
    ) = UsageKeyRow(
        id = id,
        name = "reseller-a",
        key = "sk-****abcd",
        keyDisplay = "sk-****…abcd",
        active = true,
        deleted = false,
        totals = UsageTotals(
            requests = requests,
            errors = 0,
            promptTokens = prompt,
            completionTokens = completion,
            cachedTokens = cached,
            cost = cost,
        ),
        lastUsed = "2026-12-05T10:00:00Z",
    )

    @Test
    fun `under a dollar the cost keeps four decimals`() {
        // $0.04 rendered as $%.2f reads as $0.04 too, but the cents case is the
        // one that loses: a key spending three cents a day shows $0.00 on a
        // two-decimal format every day. Tokens are the spend sum — prompt plus
        // completion, with cached reads deliberately not money spent.
        assertEquals("12 req · 1.5K tok · $0.0421", spendLine(spend()))
    }

    @Test
    fun `a dollar and above shows two decimals`() {
        assertEquals("12 req · 1.5K tok · $1.50", spendLine(spend(cost = 1.5)))
    }

    @Test
    fun `millions compact and a bare token count does not`() {
        assertEquals(
            "12 req · 1.0M tok · $0.0421",
            spendLine(spend(prompt = 999_000, completion = 1_000, cached = 0)),
        )
        assertEquals(
            "12 req · 1.2K tok · $0.0421",
            spendLine(spend(prompt = 1_000, completion = 200, cached = 0)),
        )
        assertEquals(
            "12 req · 940 tok · $0.0421",
            spendLine(spend(prompt = 900, completion = 40, cached = 0)),
        )
    }

    @Test
    fun `zero cost and one request still render a line`() {
        assertEquals("1 req · 5 tok · $0.0000", spendLine(spend(requests = 1, prompt = 5, completion = 0, cached = 0, cost = 0.0)))
    }
}