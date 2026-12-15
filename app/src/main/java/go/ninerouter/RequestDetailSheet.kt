package go.ninerouter.app

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * One request's full payload: the sheet the Request Details list opens.
 *
 * The list endpoint deliberately omits the request messages and the response
 * body - the gateway keeps them in the database until this route is called -
 * so this sheet is the only place they are readable, and it reads the same
 * route the dashboard's `View` opens (`GET /api/usage/request-details/{id}`,
 * answered as `{"detail": ...}`).
 *
 * A DialogFragment with the non-floating modal theme the other dialogs use: a
 * rotation recreates it from its arguments and re-reads, rather than leaking a
 * window whose fragment is gone.
 */
class RequestDetailSheet : DialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        dialog.window?.let { w ->
            w.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            w.setDimAmount(0.5f)
        }
        return dialog
    }

    override fun getTheme(): Int = R.style.AppTheme_Modal

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.dialog_request_detail, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<View>(R.id.request_detail_scrim).setOnClickListener { dismiss() }
        view.findViewById<Button>(R.id.request_detail_close).setOnClickListener { dismiss() }
        val rows = view.findViewById<LinearLayout>(R.id.request_detail_rows)
        val loading = view.findViewById<TextView>(R.id.request_detail_loading)
        val error = view.findViewById<TextView>(R.id.request_detail_error)
        val scroll = view.findViewById<View>(R.id.request_detail_scroll)

        lifecycleScope.launch {
            // The fragment's context is read on the main thread, before the
            // IO block, and isAdded is checked before any dereference: a
            // rotation that lands in the window between the launch and the
            // read detaches the fragment, and requireContext() inside the IO
            // block then threw IllegalStateException — the exact crash the
            // guard below claims to prevent.
            if (!isAdded) return@launch
            val appContext = requireContext()
            val requestId = requireArguments().getString(ARG_ID).orEmpty()
            val detail = withContext(Dispatchers.IO) {
                DashboardApi(appContext).usageRequestDetail(requestId)
            }
            // Same guard as ChangelogDialog: the read can outlive the view, and
            // `isAdded` is what says this fragment still has a context.
            if (!isAdded) return@launch
            loading.visibility = View.GONE
            if (detail == null) {
                error.visibility = View.VISIBLE
                return@launch
            }
            view.findViewById<TextView>(R.id.request_detail_title).text =
                detail.optString("requestedModel", detail.optString("model", ""))
                    .ifEmpty { detail.optString("provider", "") }
                    .ifEmpty { getString(R.string.request_detail_title) }
            view.findViewById<TextView>(R.id.request_detail_subtitle).text = subtitle(detail)
            scroll.visibility = View.VISIBLE
            rows.removeAllViews()
            detailFields(detail).forEach { (label, value) ->
                rows.addView(
                    LinearLayout(requireContext()).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(TextView(requireContext()).apply {
                            text = getString(label)
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelSmall)
                            setTextColor(
                                com.google.android.material.color.MaterialColors.getColor(
                                    this,
                                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                                ),
                            )
                        })
                        addView(TextView(requireContext()).apply {
                            text = value
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                        })
                    },
                )
            }
        }
    }

    private fun subtitle(detail: JSONObject): String = listOf(
        statusLabel(detail),
        detail.optString("timestamp", ""),
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    companion object {
        private const val ARG_ID = "id"

        fun new(id: String): RequestDetailSheet = RequestDetailSheet().apply {
            arguments = Bundle().apply { putString(ARG_ID, id) }
        }

        /**
         * The sheet's rows: a label resource and the value it carries.
         *
         * Only the values the gateway sent produce a row - an absent account is
         * no row, not a row saying "Default" the gateway never wrote - and the
         * reads go through the same [RequestDetailRow] parser the list uses, so
         * a row reads the same here and in the list. Pure so a test can drive
         * it from a fixture without a dialog.
         */
        internal fun detailFields(detail: JSONObject): List<Pair<Int, String>> {
            val row = RequestDetailRow.from(detail)
            val fields = mutableListOf<Pair<Int, String>>()
            fun add(label: Int, value: String) {
                if (value.isNotEmpty()) fields.add(label to value)
            }
            add(R.string.request_detail_id, row.id)
            // The model the client asked for, which is not always the one that
            // served it: the gateway stores both and the dashboard leads with
            // the requested one.
            add(
                R.string.request_detail_model,
                detail.optString("requestedModel", detail.optString("model", "")),
            )
            add(R.string.request_detail_provider, row.provider)
            add(R.string.request_detail_account, row.account)
            add(R.string.request_detail_status, row.statusLabel())
            add(R.string.request_detail_protocol, detail.optString("protocol", ""))
            add(R.string.request_detail_combo, detail.optString("combo", ""))
            add(R.string.request_detail_started, detail.optString("timestamp", ""))
            if (row.durationMs > 0) {
                add(R.string.request_detail_duration, formatDuration(row.durationMs))
            }
            row.ttftMs?.let { add(R.string.request_detail_ttft, formatDuration(it)) }
            if (row.promptTokens > 0) {
                add(R.string.request_detail_input, String.format(Locale.US, "%,d", row.promptTokens))
            }
            if (row.completionTokens > 0) {
                add(R.string.request_detail_output, String.format(Locale.US, "%,d", row.completionTokens))
            }
            if (row.savedTokens > 0) {
                add(R.string.request_detail_saved, String.format(Locale.US, "%,d", row.savedTokens))
            }
            if (row.cost > 0) {
                add(R.string.request_detail_cost, String.format(Locale.US, "$%.4f", row.cost))
            }
            add(R.string.request_detail_loop, detail.optString("loopWarning", ""))
            add(R.string.request_detail_error_label, row.detailError)
            add(R.string.request_detail_preview, preview(detail))
            return fields
        }

        private fun statusLabel(detail: JSONObject): String =
            RequestDetailRow.from(detail).statusLabel()

        /**
         * The payload the list omits: the last message sent, then the answer.
         *
         * Capped because a stored request body is unbounded - a loop warning is
         * usually attached to the largest one - and a TextVIew holding 400 KB
         * of markdown is a scroll the operator cannot get through.
         */
        private fun preview(detail: JSONObject): String {
            val request = detail.optJSONObject("request")
            val messages = request?.optJSONArray("messages")
            val last = messages?.let { if (it.length() > 0) it.optJSONObject(it.length() - 1) else null }
            val sent = (last?.optString("content").orEmpty())
                .ifEmpty { request?.optString("content").orEmpty() }
            val response = detail.optJSONObject("response")?.optString("content").orEmpty()
                .ifEmpty { detail.optString("response").orEmpty() }
            val body = listOf(sent, response).filter { it.isNotEmpty() }.joinToString("\n\n")
            if (body.length <= PREVIEW_CHARS) return body
            return body.take(PREVIEW_CHARS) + "…"
        }

        /** The web's `formatDuration`: milliseconds below a second, then tenths. */
        internal fun formatDuration(ms: Long?): String = when {
            ms == null || ms <= 0 -> "—"
            ms < 1000 -> "$ms ms"
            else -> String.format(Locale.US, "%.1f s", ms / 1000.0)
        }

        private const val PREVIEW_CHARS = 2_000
    }
}