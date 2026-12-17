package go.ninerouter.app

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The gateway's model-health loop and its per-model breakers, read natively.
 *
 * Everything here comes from two routes the gateway already serves -
 * `/api/models/health` and `/api/model-breakers` - through the app's existing
 * [DashboardApi] client. This is a read surface for the dashboard's own
 * resilience panel, not a second implementation of it: the loop is still
 * configured in the dashboard, and the only writes offered are the two reset
 * actions those routes define.
 *
 * The rows keep the gateway's own order - cooling and disabled first - because
 * an operator opening this card is asking what is refusing to work now, and a
 * healthy model must not push that off the top.
 *
 * [start] reads over IO on the host screen's [viewLifecycleOwner] scope; the
 * views it paints are held references, so a fragment torn down mid-read paints
 * into views nothing can see and nothing calls `requireContext()`, which is the
 * only failure mode the lifecycle rule guards against.
 */
class ModelHealthSection(
    private val context: Context,
    private val scope: CoroutineScope,
    private val card: View,
    private val api: DashboardApi = DashboardApi(context),
) {
    private val summary: TextView = card.findViewById(R.id.model_health_summary)
    private val error: TextView = card.findViewById(R.id.model_health_error)
    private val list: LinearLayout = card.findViewById(R.id.model_health_list)
    private val empty: TextView = card.findViewById(R.id.model_health_empty)
    private val resetAll: MaterialButton = card.findViewById(R.id.model_health_reset_all)

    /** True while a reset is in flight, so a second tap cannot double-write. */
    private var busy = false

    /** Reads both routes and paints the card. */
    fun start() {
        // Loading is painted, not assumed, the way the sibling cards
        // (CacheSection, CompressionSection, RequestDetailsSection) do: while
        // the two reads are in flight the card says so instead of keeping the
        // previous rows, or the empty note, with no indication a read runs.
        error.visibility = View.GONE
        summary.text = context.getString(R.string.model_health_loading)
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                api.modelHealth() to api.modelBreakers()
            }
            // Both reads answer as themselves, so a refusal leaves the card
            // saying so instead of answering "the loop is off, no model is
            // failing" - two claims a gateway that never answered did not
            // make.
            when (val h = loaded.first) {
                is ApiClient.Result.Ok -> when (val r = loaded.second) {
                    is ApiClient.Result.Ok -> render(
                        ModelHealth.from(h.body),
                        ModelBreakerRow.listFrom(r.body.optJSONArray("models")),
                    )
                    else -> renderError(reasonOf(r))
                }
                else -> renderError(reasonOf(h))
            }
        }
    }

    /**
     * Paints the card from known data.
     *
     * Internal and synchronous so a test can drive the same rows the network
     * path drives, with a fixture instead of a gateway - the same split
     * [ModelAliasSection.render] exists for.
     */
    internal fun render(health: ModelHealth, rows: List<ModelBreakerRow>) {
        error.visibility = View.GONE
        summary.text = context.getString(
            if (health.enabled) R.string.model_health_loop_on else R.string.model_health_loop_off,
        )
        list.removeAllViews()
        resetAll.visibility = if (rows.any { it.isBlocking }) View.VISIBLE else View.GONE
        resetAll.setOnClickListener { resetAll() }
        empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        rows.forEach { row ->
            list.addView(rowView(row, failures = failureCount(health, row)))
        }
    }

    /**
     * Shows the gateway's own reason either read did not answer, in place of
     * the rows.
     *
     * The rows, the summary and the empty note all go with it: no row this
     * card never read is painted, and a blank card beside the reason cannot
     * read as "the loop is off" or "no breaker has tripped" - claims a
     * gateway that never answered did not make. This is [ModelAliasSection]'s
     * renderError pattern, applied to the two claims [render] makes about the
     * loop and the breakers.
     */
    internal fun renderError(reason: String) {
        error.text = context.getString(R.string.model_health_error, reason)
        error.visibility = View.VISIBLE
        summary.text = ""
        list.removeAllViews()
        empty.visibility = View.GONE
        resetAll.visibility = View.GONE
    }

    companion object {
        /**
         * The failure count for one breaker row, keyed the way the gateway
         * writes it.
         *
         * The gateway's failures map is keyed by `failureKey` — **both parts
         * lowercased** (`internal/modelhealth/config.go:214`) — while the row's
         * label is the pair verbatim off the wire. A pair carrying any uppercase
         * character (`OpenAI`, `GLM-4.6`, a case-spelled `gemini-2.5-pro`)
         * therefore never matched, and the "N failures" line silently read
         * nothing while the audit and the breaker state still worked — which is
         * why this read as "the gateway reports no failures" rather than as a
         * bug. The verbatim label stays as a second lookup so a gateway that
         * ever wrote the raw pair is still answered.
         */
        internal fun failureCount(health: ModelHealth, row: ModelBreakerRow): Int {
            val key = row.provider.lowercase() + "/" + row.model.lowercase()
            return health.failures[key] ?: health.failures[row.label] ?: 0
        }
    }

    /** One breaker row: the pair, its state, and the reset that closes it. */
    private fun rowView(row: ModelBreakerRow, failures: Int): View {
        val details = buildString {
            append(row.state.ifEmpty { "-" })
            if (failures > 0) {
                append(" · ")
                append(context.resources.getQuantityString(R.plurals.model_health_failures, failures, failures))
            }
            // A cooling pair says how long until the gateway retries it; a
            // disabled one has no timer, so printed here it would read as
            // "5 seconds away" from a return that never comes.
            if (row.isBlocking && row.retryAfterSeconds > 0) {
                append(" · ")
                append(context.getString(R.string.model_health_retry_in, row.retryAfterSeconds))
            }
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(0, pad / 2, 0, pad / 2)
            addView(TextView(context).apply {
                text = context.getString(R.string.model_health_row_format, row.label, details)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            // Only a blocking row carries the action: closing a breaker that
            // is already closed is a round trip that can only fail.
            if (row.isBlocking) {
                addView(MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                    text = context.getString(R.string.model_health_reset)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                    setOnClickListener { reset(row) }
                })
            }
        }
    }

    /** Closes one breaker, then re-reads so the row shows the new state. */
    private fun reset(row: ModelBreakerRow) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    api.resetModelBreaker(row.provider, row.model)
                }
                report(result is ApiClient.Result.Ok)
                if (result is ApiClient.Result.Ok) start()
            } finally {
                // A throw from the api would otherwise leave busy true for the
                // life of the view, and every Reset button would become a
                // silent no-op.
                busy = false
            }
        }
    }

    /** Closes every breaker, then re-reads. */
    private fun resetAll() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { api.resetAllModelBreakers() }
                report(result is ApiClient.Result.Ok)
                if (result is ApiClient.Result.Ok) start()
            } finally {
                busy = false
            }
        }
    }

    private fun report(ok: Boolean) {
        android.widget.Toast.makeText(
            context,
            if (ok) R.string.model_health_reset_done else R.string.model_health_reset_failed,
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }
}