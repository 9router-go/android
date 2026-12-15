package go.ninerouter.app

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * The compression card: the tokens the gateway's compression saved in one
 * window, aggregated by the gateway itself.
 *
 * This is the sum of the `savedTokens` the request-details rows already show
 * per row, read through the same [DashboardApi] client over the same
 * `period` the Usage page sends (`24h`, resolved by the gateway's own
 * `analyticsrange`) — so a phone and the dashboard cannot disagree about what
 * the window holds. Read-only: the dashboard owns every write, and a second
 * compression surface here would be a second implementation of one feature.
 *
 * The three states are kept apart on purpose. A window the gateway answered
 * with zero runs is a window (rendered with the echoed label), a gateway that
 * did not answer at all is an error, and a read in flight is a loading line —
 * painting any one of them as another is the failure this split exists for.
 *
 * [start] reads over IO on the host screen's [viewLifecycleOwner] scope; the
 * views it paints are held references, the same contract
 * [ModelHealthSection] keeps.
 */
class CompressionSection(
    private val context: Context,
    private val scope: CoroutineScope,
    private val card: View,
    private val api: DashboardApi = DashboardApi(context),
) {
    private val window: TextView = card.findViewById(R.id.compression_window)
    private val summary: TextView = card.findViewById(R.id.compression_summary)
    private val cost: TextView = card.findViewById(R.id.compression_cost)
    private val list: LinearLayout = card.findViewById(R.id.compression_list)
    private val empty: TextView = card.findViewById(R.id.compression_empty)
    private val error: TextView = card.findViewById(R.id.compression_error)

    /** Reads the card and paints it. */
    fun start() {
        // Loading is painted, not assumed: the read is one loopback request,
        // and while it is in flight the card says so rather than showing the
        // zeroes a not-yet-arrived answer would leave behind.
        error.visibility = View.GONE
        empty.visibility = View.GONE
        // The previous window's money figure and period label are not this
        // read's answer: leaving either visible under 'Loading…' is a stale
        // number the operator reads as the one in flight.
        cost.visibility = View.GONE
        window.text = ""
        list.removeAllViews()
        summary.visibility = View.VISIBLE
        summary.setText(R.string.compression_loading)
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { api.compressionAnalytics() }
            render(loaded)
        }
    }

    /**
     * Paints the card from known data.
     *
     * Internal and synchronous so a test can drive the same views the network
     * path drives, with a fixture instead of a gateway. A `null` read is the
     * gateway not answering — the error line, never the empty one.
     */
    internal fun render(loaded: CompressionAnalytics?) {
        if (loaded == null) {
            summary.visibility = View.GONE
            cost.visibility = View.GONE
            empty.visibility = View.GONE
            error.visibility = View.VISIBLE
            return
        }
        error.visibility = View.GONE
        // The echoed label is rendered verbatim: an empty window reads as the
        // window it is, and a window answered for a different period than the
        // one asked for is visible as such.
        window.text = context.getString(R.string.compression_window, loaded.period)
        list.removeAllViews()
        if (loaded.isEmpty) {
            summary.visibility = View.GONE
            cost.visibility = View.GONE
            empty.visibility = View.VISIBLE
            empty.text = context.getString(R.string.compression_empty, loaded.period)
            return
        }
        empty.visibility = View.GONE
        summary.visibility = View.VISIBLE
        summary.text = compressionLine(
            loaded.requests,
            loaded.tokensSaved,
            loaded.avgSavingsPct,
        )
        cost.visibility = View.VISIBLE
        cost.text = context.getString(
            R.string.compression_cost,
            usdText(loaded.estimatedUsdSaved),
        )
        loaded.byModel.forEach { row -> list.addView(modelRow(row)) }
    }

    /** One model row: the gateway's model name, then its savings. */
    private fun modelRow(row: CompressionModelRow): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        val pad = (12 * resources.displayMetrics.density).toInt()
        setPadding(0, pad / 2, 0, pad / 2)
        addView(TextView(context).apply {
            text = row.model
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(TextView(context).apply {
            text = compressionCell(row.runs, row.tokensSaved, row.avgSavingsPct)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        })
    }
}

/**
 * The card's summary line: runs, tokens saved, average savings percent.
 *
 * The conventions are [spendLine]'s — tokens compact at K and M because a
 * busy window reaches six figures, percent keeps one decimal like the Usage
 * card's success share — so the two cards on one screen read in one dialect.
 */
internal fun compressionLine(runs: Long, tokensSaved: Long, avgSavingsPct: Double): String =
    String.format(Locale.US, "%d runs", runs) +
        " · " + compactTokens(tokensSaved) + " tok saved" +
        " · " + String.format(Locale.US, "%.1f%%", avgSavingsPct) + " avg"

/** One model row's numbers: runs, tokens saved, percent, without words. */
internal fun compressionCell(runs: Long, tokensSaved: Long, avgSavingsPct: Double): String =
    String.format(Locale.US, "%d", runs) +
        " · " + compactTokens(tokensSaved) +
        " · " + String.format(Locale.US, "%.1f%%", avgSavingsPct)