package go.ninerouter.app

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import go.ninerouter.app.R

/**
 * The compression card's parsing and its derived lines, proven offline.
 *
 * `GET /api/analytics/compression` had no client: the "tokens saved" the
 * request-details rows already show per row, aggregated by the gateway into
 * one window. Every parse here fails the same silent way the other dashboard
 * reads do - a field named differently in the gateway's response than here
 * parses as 0 and the card reads an empty window over a gateway that
 * answered - so the fixture is the shape the upstream handler writes
 * (`internal/db/compression_analytics.go`, `CompressionAnalyticsSummary`),
 * not an invented convenient one.
 *
 * The window label is echoed by the handler (`summary.Period = win.Label(raw)`)
 * and is what an empty card renders: an empty window is a window, not a zero.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CompressionAnalyticsTest {

    /**
     * The wire shape of `/api/analytics/compression?period=24h`: the totals,
     * the per-model breakdown the card ranks, and the receipt-based dollar
     * estimate. Maps are objects keyed by the group's own name, the way the
     * handler marshals `map[string]CompressionModelStats`.
     */
    private fun answer(): JSONObject = JSONObject(
        """
        {
          "totalRequests": 42,
          "totalTokensSaved": 123456,
          "avgSavingsPct": 37.6,
          "avgDurationMs": 812,
          "byMode": {
            "rtk": {"count": 40, "tokensSaved": 120000, "avgSavingsPct": 38.2, "skipped": 2}
          },
          "byProvider": {"claude": {"count": 30, "tokensSaved": 90000}},
          "byModel": {
            "glm-5": {"count": 12, "tokensSaved": 33456, "avgSavingsPct": 28.4},
            "claude-opus-4": {"count": 30, "tokensSaved": 90000, "avgSavingsPct": 41.5}
          },
          "trend": [
            {"hour": "2026-12-05T10:00:00Z", "count": 12, "tokensSaved": 40000}
          ],
          "totalSkipped": 2,
          "period": "24h",
          "realUsage": {
            "requestsWithReceipts": 30,
            "promptTokens": 150000,
            "completionTokens": 5000,
            "totalTokens": 155000,
            "estimatedUsdSaved": 0.37,
            "bySource": {"anthropic": 90000}
          },
          "roiTokensPerMs": 3.6
        }
        """.trimIndent(),
    )

    // ── the parser ────────────────────────────────────────────────────

    @Test
    fun `compression analytics reads the totals the card renders`() {
        val stats = CompressionAnalytics.from(answer())

        assertEquals(42L, stats.requests)
        assertEquals(123_456L, stats.tokensSaved)
        assertEquals(37.6, stats.avgSavingsPct, 1e-9)
        assertEquals(812L, stats.avgDurationMs)
        assertEquals(2L, stats.skipped)
        // The dollar figure is the receipts-based estimate the handler
        // computes, not one the client derives from the token count.
        assertEquals(0.37, stats.estimatedUsdSaved, 1e-9)
        // The echoed window is what the card renders, verbatim.
        assertEquals("24h", stats.period)
        assertTrue(!stats.isEmpty)
    }

    @Test
    fun `per-model rows are ranked by the tokens they saved`() {
        val stats = CompressionAnalytics.from(answer())

        assertEquals(listOf("claude-opus-4", "glm-5"), stats.byModel.map { it.model })
        val top = stats.byModel[0]
        assertEquals(30L, top.runs)
        assertEquals(90_000L, top.tokensSaved)
        assertEquals(41.5, top.avgSavingsPct, 1e-9)
        assertEquals(12L, stats.byModel[1].runs)
    }

    @Test
    fun `an empty window parses as an empty window, not as a failed read`() {
        // The gateway's answer for a window with no telemetry: zeroes plus the
        // echoed period. The card must read this as "nothing in 7d", which is
        // only possible if the parser returns a summary rather than null.
        val stats = CompressionAnalytics.from(
            JSONObject(
                """
                {"totalRequests": 0, "totalTokensSaved": 0, "avgSavingsPct": 0,
                 "totalSkipped": 0, "period": "7d", "byModel": {}}
                """.trimIndent(),
            ),
        )

        assertEquals("7d", stats.period)
        assertTrue(stats.isEmpty)
        assertTrue(stats.byModel.isEmpty())
        assertEquals(0.0, stats.estimatedUsdSaved, 1e-9)
    }

    @Test
    fun `a body with no fields parses as zeroes not nulls`() {
        val stats = CompressionAnalytics.from(JSONObject("{}"))

        assertEquals(0L, stats.requests)
        assertEquals(0L, stats.tokensSaved)
        assertEquals(0.0, stats.avgSavingsPct, 1e-9)
        assertTrue(stats.byModel.isEmpty())
    }

    // ── the route ─────────────────────────────────────────────────────

    @Test
    fun `compressionUrl pins the route and its period query`() {
        // The gateway registers GET /api/analytics/compression
        // (internal/handlers/router.go:352) and reads `period` the way the
        // rest of the Usage page sends it.
        assertEquals(
            "/api/analytics/compression?period=24h",
            DashboardApi.compressionUrl("24h"),
        )
        assertEquals(
            "/api/analytics/compression?period=7d",
            DashboardApi.compressionUrl("7d"),
        )
        // The period is the only value in the query, so it goes through the
        // house encoder rather than being interpolated raw.
        assertEquals(
            "/api/analytics/compression?period=a%20b",
            DashboardApi.compressionUrl("a b"),
        )
    }

    // ── the derived numbers ───────────────────────────────────────────

    @Test
    fun `the summary line formats runs tokens and percent like the spend line`() {
        // The same conventions spendLine pins: tokens compact at K and M,
        // percent keeps one decimal like the Usage card's success share.
        assertEquals(
            "42 runs · 123.5K tok saved · 37.6% avg",
            compressionLine(42, 123_456, 37.6),
        )
        assertEquals(
            "1 runs · 940 tok saved · 0.0% avg",
            compressionLine(1, 940, 0.0),
        )
        assertEquals(
            "3 runs · 2.0M tok saved · 12.3% avg",
            compressionLine(3, 2_000_000, 12.34),
        )
    }

    @Test
    fun `estimated savings format like the spend line's cost`() {
        // Fractions of a cent keep four decimals: a two-decimal format renders
        // real compression savings as $0.00.
        assertEquals("$0.3700", usdText(0.37))
        assertEquals("$0.0000", usdText(0.0))
        assertEquals("$1.50", usdText(1.5))
    }

    @Test
    fun `one model row reads runs saved and percent`() {
        assertEquals(
            "30 · 90.0K · 41.5%",
            compressionCell(30, 90_000, 41.5),
        )
    }

    // ── the card's empty state ────────────────────────────────────────

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /**
     * The empty window paints the window, and a data window paints the rows.
     *
     * Proved against the inflated home layout because the claim is about the
     * views the renderer fills: an empty answer that left the summary line at
     * its zeroes, or a data answer that left the empty text visible, is a card
     * reading the wrong thing on a gateway that answered.
     */
    @Test
    fun `the card paints an empty window as a window and a full one as rows`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.compression_card)
        check(card != null) { "the compression card is missing from the home layout" }

        val section = CompressionSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        val empty = card.findViewById<TextView>(R.id.compression_empty)
        val error = card.findViewById<TextView>(R.id.compression_error)
        val summary = card.findViewById<TextView>(R.id.compression_summary)
        val window = card.findViewById<TextView>(R.id.compression_window)
        val list = card.findViewById<LinearLayout>(R.id.compression_list)

        // An unanswered gateway is an error, not an empty window: the two read
        // differently and must not share a line.
        section.render(null)
        check(error.visibility == View.VISIBLE) { "an unanswered read must say so" }
        check(empty.visibility != View.VISIBLE) { "a failure is not an empty window" }

        // Empty window over the echoed label.
        section.render(CompressionAnalytics.from(JSONObject("""{"period":"7d"}""")))
        check(error.visibility != View.VISIBLE) { "an answered window is not an error" }
        check(empty.visibility == View.VISIBLE) { "an empty window must say so" }
        check(empty.text.toString().contains("7d")) {
            "the empty line must name the window it is empty over: ${empty.text}"
        }
        check(window.text.toString().contains("7d")) {
            "the window label must be the echoed one: ${window.text}"
        }
        check(list.childCount == 0) { "an empty window has no rows" }

        // A window with data: the summary, the cost and one row per model.
        section.render(CompressionAnalytics.from(answer()))
        check(empty.visibility != View.VISIBLE) { "a window with data is not empty" }
        assertEquals(
            "42 runs · 123.5K tok saved · 37.6% avg",
            summary.text.toString(),
        )
        check(list.childCount == 2) { "one row per model; got ${list.childCount}" }
        val firstRow = list.getChildAt(0) as LinearLayout
        val firstText = (0 until firstRow.childCount)
            .map { firstRow.getChildAt(it) }
            .filterIsInstance<TextView>()
            .joinToString(" ") { it.text.toString() }
        check(firstText.contains("claude-opus-4")) { "the top saver leads: $firstText" }
        check(firstText.contains("30 · 90.0K · 41.5%")) { "row numbers: $firstText" }
    }

    @Test
    fun `start paints the loading line before the read answers`() {
        // Deterministic offline: the claim is only what start() paints
        // synchronously - the read itself runs on IO behind a real
        // DashboardApi, and a card showing the zeroes of an answer that has
        // not arrived yet is the failure this catches.
        val context = themedContext()
        val view = android.view.LayoutInflater.from(context)
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.compression_card)
        CompressionSection(context, CoroutineScope(Dispatchers.Unconfined), card, DashboardApi(context)).start()

        val summary = card.findViewById<TextView>(R.id.compression_summary)
        check(summary.visibility == View.VISIBLE) { "the loading line must be visible" }
        assertEquals(
            context.getString(R.string.compression_loading),
            summary.text.toString(),
        )
        check(card.findViewById<TextView>(R.id.compression_error).visibility != View.VISIBLE) {
            "a read in flight is not an error"
        }
    }

    @Test
    fun `start paints no stale cost or window under the loading line`() {
        // The previous window's answer: a cost line with a dollar figure and
        // the echoed period label. start() must clear both, or a resume shows
        // last window's money under 'Loading…' until this read lands.
        val context = themedContext()
        val view = android.view.LayoutInflater.from(context)
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.compression_card)
        val section = CompressionSection(
            context,
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(context),
        )
        val cost = card.findViewById<TextView>(R.id.compression_cost)
        val window = card.findViewById<TextView>(R.id.compression_window)

        section.render(CompressionAnalytics.from(answer()))
        assertEquals(View.VISIBLE, cost.visibility)
        check(window.text.toString().contains("24h")) { "window label: ${window.text}" }

        section.start()
        assertEquals(View.GONE, cost.visibility)
        assertEquals("", window.text.toString())
    }
}