package go.ninerouter.app

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The gateway's Request Details table, one page of it, read natively.
 *
 * The same read the dashboard's Details tab makes - `/api/usage/request-details`
 * at the web's own page size - through the app's existing [DashboardApi] client,
 * with the two badges an operator scans for (loop warning, tokens saved) riding
 * on each row and the full payload for the tapped row in the sheet the caller
 * opens. This is not a second Request Details table: one page, the newest
 * twenty requests, and the count says when the window holds more (§4.8).
 *
 * [start] reads over IO on the host screen's view-lifecycle scope, the way
 * [ModelHealthSection] does: the scope is cancelled when the view goes, so a
 * rotation mid-read paints nothing rather than reaching a detached fragment,
 * and nothing here calls `requireContext()`.
 */
class RequestDetailsSection(
    private val context: Context,
    private val scope: CoroutineScope,
    private val card: View,
    private val onOpen: (RequestDetailRow) -> Unit,
    private val api: DashboardApi = DashboardApi(context),
) {
    private val list: LinearLayout = card.findViewById(R.id.request_details_list)
    private val empty: TextView = card.findViewById(R.id.request_details_empty)
    private val loading: TextView = card.findViewById(R.id.request_details_loading)
    private val error: TextView = card.findViewById(R.id.request_details_error)
    private val retry: MaterialButton = card.findViewById(R.id.request_details_retry)
    private val count: TextView = card.findViewById(R.id.request_details_count)

    /** The row set last drawn, so a re-read does not re-inflate identical rows. */
    private var lastPaintedSignature: String? = null

    /** Reads the newest page and paints the card. */
    fun start() {
        loading.visibility = View.VISIBLE
        error.visibility = View.GONE
        retry.visibility = View.GONE
        scope.launch {
            val read = withContext(Dispatchers.IO) { api.usageRequestDetailsRead() }
            render(
                read.page,
                answered = read.result is ApiClient.Result.Ok,
                reason = reasonOf(read.result),
            )
        }
    }

    /**
     * Paints the card from known data.
     *
     * Internal and synchronous so a test can drive the same rows the network
     * path drives, with a fixture instead of a gateway - the same split
     * [ModelHealthSection.render] and `HomeFragment.renderVaultRowsForTest`
     * exist for.
     */
    internal fun render(page: RequestDetailsPage, answered: Boolean = true, reason: String = "") {
        loading.visibility = View.GONE
        error.visibility = if (answered) View.GONE else View.VISIBLE
        if (!answered && reason.isNotEmpty()) {
            error.text = context.getString(R.string.request_details_error_reason, reason)
        }

        retry.visibility = if (answered) View.GONE else View.VISIBLE
        retry.setOnClickListener { start() }
        empty.visibility = if (answered && page.rows.isEmpty()) View.VISIBLE else View.GONE
        count.visibility = if (page.rows.isEmpty()) View.GONE else View.VISIBLE
        if (page.rows.isNotEmpty()) {
            count.text =
                if (page.hasMore) {
                    context.resources.getQuantityString(R.plurals.request_details_count_page, page.total, page.rows.size, page.total)
                } else {
                    context.resources.getQuantityString(R.plurals.request_details_count_all, page.rows.size, page.rows.size)
                }
        }
        // Called from onResume on every return to the tab, so the row set is
        // compared before rebuilding: removeAllViews on every read would throw
        // away and re-inflate twenty rows for a page that rarely changes - the
        // same guard the address card's lastAddressSignature applies. A failed
        // read always repaints, and resets the signature, so an error state is
        // never mistaken for a painted page.
        val signature = page.rows.joinToString("|") { "${it.id}|${meta(it)}" }
        if (answered && signature == lastPaintedSignature) return
        lastPaintedSignature = if (answered) signature else null
        list.removeAllViews()
        page.rows.forEach { list.addView(rowView(it)) }
    }

    /** One row: what was called, what it cost, and the two badges. */
    private fun rowView(row: RequestDetailRow): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        val pad = (12 * resources.displayMetrics.density).toInt()
        setPadding(0, pad / 2, 0, pad / 2)
        setOnClickListener { onOpen(row) }
        addView(TextView(context).apply {
            text = row.model.ifEmpty { row.provider }.ifEmpty { row.id }
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        })
        addView(TextView(context).apply {
            text = meta(row)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            setTextColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant),
            )
        })
    }

    /** The row's second line: status, timings, counts, then the badges. */
    private fun meta(row: RequestDetailRow): String {
        val parts = mutableListOf<String>()
        val status = row.statusLabel()
        if (status.isNotEmpty()) parts.add(status)
        if (row.durationMs > 0) {
            parts.add(context.getString(R.string.request_details_ms, usGroup(row.durationMs)))
        }
        if (row.promptTokens > 0 || row.completionTokens > 0) {
            parts.add(
                context.getString(
                    R.string.request_details_tokens,
                    usGroup(row.promptTokens),
                    usGroup(row.completionTokens),
                ),
            )
        }
        if (row.cost > 0) {
            parts.add(
                context.getString(R.string.request_details_cost, String.format(Locale.US, "%.4f", row.cost)),
            )
        }
        if (row.loopWarning) parts.add(context.getString(R.string.request_details_loop))
        if (row.savedTokens > 0) {
            parts.add(context.getString(R.string.request_details_saved, usGroup(row.savedTokens)))
        }
        return parts.joinToString(" · ")
    }
}

/**
 * A whole count in US grouping, the convention every other figure in this app
 * is drawn with.
 *
 * The `%,d` flag in a string resource is locale-sensitive: `getString(id, args)`
 * formats through the resource configuration's locale, so on a phone whose
 * locale writes the group separator as a dot (de, fr, id, ru, most of Europe —
 * most of the world) `%,d` spelled `1.200` beside a US-pinned `$0.0123` on the
 * same row: one line, two number conventions. An en_US device never saw it,
 * which is why it shipped.
 *
 * Grouping happens here rather than in the resource, and the resources carry
 * `%1$s` — which pins the separator no matter what locale reads the string.
 */
internal fun usGroup(value: Long): String = String.format(Locale.US, "%,d", value)