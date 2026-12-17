package go.ninerouter.app

import android.content.Context
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The gateway's semantic-cache entries, read natively.
 *
 * Everything here comes from three routes the gateway already serves -
 * `GET /api/cache/entries`, `DELETE /api/cache/entries` and
 * `POST /api/cache/semantic/invalidate` - through the app's existing
 * [DashboardApi] client. The aggregate `GET /api/cache` answers how much is
 * cached; this card answers which cached prompt is stale, and offers the two
 * verbs that act on one of them without the all-or-nothing
 * `DELETE /api/cache` hammer.
 *
 * `getSemanticCache()` falls back to a disabled cache when the wiring is
 * absent, so the gateway answers `{"entries":[],"pagination":{...}}` for a
 * cache that is off: an empty list is the honest render there, and it is only
 * a failure when the call itself did not answer.
 *
 * [start] reads over IO on the host screen's [viewLifecycleOwner] scope; the
 * views it paints are held references, so a fragment torn down mid-read paints
 * into views nothing can see and nothing calls `requireContext()`, which is
 * the only failure mode the lifecycle rule guards against.
 */
class CacheSection(
    private val context: Context,
    private val scope: CoroutineScope,
    private val card: View,
    private val api: DashboardApi = DashboardApi(context),
) {
    private val summary: TextView = card.findViewById(R.id.cache_summary)
    private val list: LinearLayout = card.findViewById(R.id.cache_list)
    private val empty: TextView = card.findViewById(R.id.cache_empty)
    private val error: TextView = card.findViewById(R.id.cache_error)
    private val progress: View = card.findViewById(R.id.cache_progress)
    private val modelInput: EditText = card.findViewById(R.id.cache_model)
    private val invalidate: MaterialButton = card.findViewById(R.id.cache_invalidate)

    /** True while a write is in flight, so a second tap cannot double-write. */
    private var busy = false

    init {
        invalidate.setOnClickListener { invalidateModel() }
        // The field declares imeOptions=actionDone, so its action key must do
        // what the button beside it does: an operator who types a model and
        // presses Done would otherwise watch a live control do nothing.
        modelInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                invalidateModel()
                true
            } else {
                false
            }
        }
    }

    /** Reads one page of entries and paints the card. */
    fun start() {
        progress.visibility = View.VISIBLE
        error.visibility = View.GONE
        scope.launch {
            val result = withContext(Dispatchers.IO) { api.cacheEntries() }
            progress.visibility = View.GONE
            when (result) {
                is ApiClient.Result.Ok -> render(CacheEntriesPage.from(result.body))
                else -> renderError(reasonOf(result))
            }
        }
    }

    /**
     * Paints the card from known data.
     *
     * Internal and synchronous so a test can drive the same rows the network
     * path drives, with a fixture instead of a gateway - the same split
     * [ModelHealthSection.render] exists for.
     */
    internal fun render(page: CacheEntriesPage) {
        summary.text = if (page.total > page.entries.size) {
            context.resources.getQuantityString(
                R.plurals.cache_summary_page,
                page.entries.size,
                page.entries.size,
                page.total,
                page.tokensSaved,
            )
        } else {
            context.resources.getQuantityString(R.plurals.cache_summary, page.entries.size, page.entries.size, page.tokensSaved)
        }
        error.visibility = View.GONE
        list.removeAllViews()
        empty.visibility = if (page.entries.isEmpty()) View.VISIBLE else View.GONE
        invalidate.isEnabled = !busy
        page.entries.forEach { entry -> list.addView(rowView(entry)) }
    }

    /** Shows the gateway's own reason the read did not answer. */
    internal fun renderError(reason: String) {
        error.text = context.getString(R.string.cache_error, reason)
        error.visibility = View.VISIBLE
        summary.text = ""
        list.removeAllViews()
        empty.visibility = View.GONE
        progress.visibility = View.GONE
        // A failed re-read after a write must not take the card's only verb
        // with it: the write is done, and the next read is offered again by
        // the same button the operator just used.
        invalidate.isEnabled = !busy
    }

    /**
     * The delete, driven from a test with a loopback gateway in place of a
     * real one — the same synchronous split [render] exists for.
     */
    internal fun deleteForTest(entry: CacheEntry) = delete(entry)

    /** One entry row: the signature and its model, its hits and saved tokens, its delete. */
    private fun rowView(entry: CacheEntry): View {
        val text = context.resources.getQuantityString(
            R.plurals.cache_row_format,
            entry.hitCount.toInt(),
            entry.label,
            entry.model.ifEmpty { context.getString(R.string.cache_row_no_model) },
            entry.hitCount,
            entry.tokensSaved,
        )
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(0, pad / 2, 0, pad / 2)
            addView(TextView(context).apply {
                this.text = text
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            // A row the gateway gave neither id nor signature cannot name
            // itself to the delete route, so it carries no action rather than
            // one that can only fail.
            if (entry.deleteKey.isNotEmpty()) {
                addView(MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                    this.text = context.getString(R.string.cache_delete)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                    setOnClickListener { confirmDelete(entry) }
                })
            }
        }
    }

    /**
     * Confirms before the delete, then deletes and re-reads.
     *
     * The re-read is the confirmation: the gateway answers `{"success":bool}`
     * for a delete, and false means nothing matched - which is only visible
     * as a row that stayed.
     */
    private fun confirmDelete(entry: CacheEntry) {
        if (busy) return
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.cache_delete_title)
            .setMessage(context.getString(R.string.cache_delete_message, entry.label))
            .setPositiveButton(R.string.cache_delete) { _, _ -> delete(entry) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun delete(entry: CacheEntry) {
        if (busy) return
        busy = true
        invalidate.isEnabled = false
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { api.deleteCacheEntry(entry.deleteKey) }
                // Defaulted to false: `{"success":false}` is a 200 about a row that
                // is already gone, not a failed write, and a body that omits the
                // key says nothing about the row — the re-read below repaints the
                // authoritative state either way, so the missing flag must not
                // report a deletion over a row that is still cached.
                report(
                    result is ApiClient.Result.Ok && result.body.optBoolean("success", false),
                    R.string.cache_deleted,
                    R.string.cache_delete_failed,
                )
                start()
            } finally {
                // A write or re-read that throws must not take the card's only
                // verb with it: the write is done either way, and the next read
                // is offered again by the same button the operator just used.
                busy = false
                invalidate.isEnabled = true
            }
        }
    }

    /** Invalidates every entry of one model, then re-reads. */
    private fun invalidateModel() {
        val model = modelInput.text.toString().trim()
        if (busy) return
        if (model.isEmpty()) {
            // The gateway would answer Refused(400, "model or prefix is
            // required") (cache.go HandleInvalidateSemanticCache); a tap that
            // produces neither a write nor a word is a dead button, so the
            // refusal is said here rather than swallowed.
            report(
                false,
                R.string.cache_invalidate_done,
                R.string.cache_invalidate_needs_model,
            )
            return
        }
        busy = true
        invalidate.isEnabled = false
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { api.invalidateCacheEntries(model = model) }
                report(
                    result is ApiClient.Result.Ok,
                    R.string.cache_invalidate_done,
                    R.string.cache_invalidate_failed,
                )
                start()
            } finally {
                // The same contract the delete keeps: a write or re-read that
                // throws must not leave the verb dead with no reason shown.
                busy = false
                invalidate.isEnabled = true
            }
        }
    }

    private fun report(ok: Boolean, done: Int, failed: Int) {
        Toast.makeText(
            context,
            if (ok) done else failed,
            Toast.LENGTH_SHORT,
        ).show()
    }
}

/** The read failures the card reports, in the gateway's own words where it gave one. */
internal fun reasonOf(result: ApiClient.Result): String = when (result) {
    is ApiClient.Result.Ok -> ""
    is ApiClient.Result.Refused -> result.message.ifEmpty { "HTTP ${result.code}" }
    is ApiClient.Result.Unauthorized -> "unauthorized"
    is ApiClient.Result.Unreachable -> result.reason
    is ApiClient.Result.Unreadable -> result.reason
}