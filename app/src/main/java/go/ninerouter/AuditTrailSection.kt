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
 * The gateway's own audit trail, read natively.
 *
 * Everything here comes from three routes the gateway already serves —
 * `GET /api/audit`, `GET /api/audit/status`, `GET /api/audit/verify` — through
 * the app's existing [DashboardApi] client, which already carries the
 * dashboard credential. This is a reader for the operator's phone, not a
 * second implementation of the dashboard's Audit page (§4.8): the rows are
 * the gateway's, in the gateway's order, and the only verb offered is the
 * verify the same route exposes. A chain that no longer verifies is the row
 * that matters, so the verify button sits with the list rather than on a
 * screen of its own.
 *
 * An unanswered read and an answered empty log are drawn differently: the
 * error line carries the gateway's own reason, the empty line says there is
 * nothing recorded. A missing recorder is reported by the gateway
 * (`stats.enabled=false`) rather than faked here.
 *
 * [start] reads over IO on the host screen's [viewLifecycleOwner] scope; the
 * views it paints are held references, so a fragment torn down mid-read
 * paints into views nothing can see and nothing calls `requireContext()`,
 * which is the only failure mode the lifecycle rule guards against.
 */
class AuditTrailSection(
    private val context: Context,
    private val scope: CoroutineScope,
    private val card: View,
    private val api: DashboardApi = DashboardApi(context),
) {
    private val summary: TextView = card.findViewById(R.id.audit_trail_summary)
    private val list: LinearLayout = card.findViewById(R.id.audit_trail_list)
    private val empty: TextView = card.findViewById(R.id.audit_trail_empty)
    private val error: TextView = card.findViewById(R.id.audit_trail_error)
    private val progress: View = card.findViewById(R.id.audit_trail_progress)
    private val verify: MaterialButton = card.findViewById(R.id.audit_trail_verify)
    private val verifyResult: TextView = card.findViewById(R.id.audit_trail_verify_result)

    /** True while a verify is in flight, so a second tap cannot double-run it. */
    private var busy = false

    init {
        verify.setOnClickListener { verifyChain() }
    }

    /** Reads one page plus the recorder's status, and paints the card. */
    fun start() {
        progress.visibility = View.VISIBLE
        error.visibility = View.GONE
        scope.launch {
            val read = withContext(Dispatchers.IO) { api.auditEntries() to api.auditStatus() }
            progress.visibility = View.GONE
            when (val result = read.first) {
                is ApiClient.Result.Ok -> render(AuditPage.from(result.body), read.second)
                else -> renderError(reasonOf(result))
            }
        }
    }

    /**
     * Paints the card from known data.
     *
     * Internal and synchronous so a test can drive the same rows the network
     * path drives, with a fixture instead of a gateway - the same split
     * [CacheSection.render] exists for.
     */
    internal fun render(page: AuditPage, status: AuditStatus?) {
        val line = statusLine(status)
        // A cursor is the gateway saying the page was full and there is more:
        // painting the 50 rows as the whole trail is the card claiming the
        // gateway has no history past them.
        summary.text = if (page.nextCursor != null) {
            context.getString(R.string.audit_rows_truncated, line, page.entries.size)
        } else {
            line
        }
        error.visibility = View.GONE
        list.removeAllViews()
        empty.visibility = if (page.entries.isEmpty()) View.VISIBLE else View.GONE
        verify.isEnabled = !busy
        page.entries.forEach { entry -> list.addView(rowView(entry)) }
    }

    /** Shows the gateway's own reason the read did not answer. */
    internal fun renderError(reason: String) {
        error.text = context.getString(R.string.audit_error, reason)
        error.visibility = View.VISIBLE
        summary.text = ""
        list.removeAllViews()
        empty.visibility = View.GONE
        // The verify line outlives the read it answered about: leaving it
        // under a card that just failed reads a verified chain over an
        // error, and a verify on a read that did not answer has nothing
        // to run against.
        verify.isEnabled = false
        verifyResult.text = ""
    }

    /**
     * The recorder's status line: retention while it is armed, the gateway's
     * own "off" when the flag says so, and an unknown when the status route
     * did not answer at all — three different states, none of them invented.
     */
    internal fun statusLine(status: AuditStatus?): String = when {
        status == null -> context.getString(R.string.audit_status_unknown)
        !status.enabled -> context.getString(R.string.audit_status_off)
        status.retentionDays > 0 ->
            context.resources.getQuantityString(
                R.plurals.audit_status_on,
                status.written.toInt(),
                status.retentionDays,
                status.written.toInt(),
            )
        else -> context.resources.getQuantityString(R.plurals.audit_status_no_retention, status.written.toInt(), status.written.toInt())
    }

    /** One row: what it did and who to, then when, how, and with what result. */
    private fun rowView(entry: AuditEntry): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(context).apply {
            text = context.getString(
                R.string.audit_row,
                entry.action.ifEmpty { "-" },
                entry.actor,
                entry.target,
            )
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextIsSelectable(true)
        })
        addView(TextView(context).apply {
            text = context.getString(
                R.string.audit_row_detail,
                entry.outcome.ifEmpty { "-" },
                entry.time,
                entry.method,
                entry.route.ifEmpty { "-" },
                entry.statusCode,
            )
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
            setTextIsSelectable(true)
        })
    }

    /**
     * Recomputes the hash chain and reports the gateway's own answer.
     *
     * A 503 is "the trail is not enabled", which reads as unavailable — it is
     * not a broken chain, and saying otherwise would send an operator
     * hunting a tampering that the gateway never claimed.
     */
    private fun verifyChain() {
        if (busy) return
        busy = true
        verify.isEnabled = false
        verifyResult.text = context.getString(R.string.audit_verify_running)
        scope.launch {
            val result = withContext(Dispatchers.IO) { api.auditVerify() }
            busy = false
            verify.isEnabled = true
            renderVerify(result)
        }
    }

    /**
     * Paints the verify line from a known answer.
     *
     * Internal and synchronous for the same reason [render] is: a test drives
     * the same mapping the network path drives, with a fixture report.
     */
    internal fun renderVerify(result: ApiClient.Result) {
        verifyResult.text = verifyLine(result)
    }

    private fun verifyLine(result: ApiClient.Result): String = when (result) {
        is ApiClient.Result.Ok -> {
            val body = result.body
            if (body.optBoolean("ok", false)) {
                context.getString(
                    R.string.audit_verify_ok,
                    body.optInt("entries", 0),
                    body.optInt("chains", 0),
                )
            } else {
                val breaks = body.optJSONArray("breaks")
                val reason = breaks?.optJSONObject(0)?.optString("reason", "").orEmpty()
                val count = breaks?.length() ?: 0
                // The gateway stops verifying at maxBreaks and says so with
                // truncated; the painted count is then a floor, and reading it
                // as the total states a tampered chain as exactly as broken as
                // the cap allows.
                if (body.optBoolean("truncated", false)) {
                    context.resources.getQuantityString(R.plurals.audit_verify_broken_truncated, count, count, reason)
                } else {
                    context.resources.getQuantityString(R.plurals.audit_verify_broken, count, count, reason)
                }
            }
        }
        else -> context.getString(R.string.audit_verify_unavailable, reasonOf(result))
    }
}