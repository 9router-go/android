package go.ninerouter.app

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The gateway's model-alias map, read natively, with the two writes it exposes.
 *
 * Everything here comes from three routes the gateway already serves -
 * `GET /api/models/alias`, `PUT /api/models/alias` and
 * `DELETE /api/models/alias?alias=` - through the app's existing
 * [DashboardApi] client. The map is what makes a client's model name
 * resolve: a tool calling a house name gets "model not found" from the
 * gateway, and until now the only way to see which name maps to which model
 * was the desktop dashboard. This is that map on the phone, and nothing
 * more - the alias is still set and cleared in the dashboard if the operator
 * prefers it, because both surfaces write the same KV row.
 *
 * [start] reads over IO on the host screen's [viewLifecycleOwner] scope; the
 * views it paints are held references, so a fragment torn down mid-read
 * paints into views nothing can see and nothing calls `requireContext()`,
 * which is the only failure mode the lifecycle rule guards against.
 */
class ModelAliasSection(
    private val context: Context,
    private val scope: CoroutineScope,
    private val card: View,
    private val api: DashboardApi = DashboardApi(context),
) {
    private val summary: TextView = card.findViewById(R.id.model_alias_summary)
    private val list: LinearLayout = card.findViewById(R.id.model_alias_list)
    private val empty: TextView = card.findViewById(R.id.model_alias_empty)
    private val error: TextView = card.findViewById(R.id.model_alias_error)
    private val aliasInput: EditText = card.findViewById(R.id.model_alias_alias)
    private val modelInput: EditText = card.findViewById(R.id.model_alias_model)
    private val addButton: MaterialButton = card.findViewById(R.id.button_model_alias_add)
    private val status: TextView = card.findViewById(R.id.model_alias_status)

    /** The last map the gateway answered, kept so a write can repaint it. */
    private var rows: List<ModelAliasRow> = emptyList()

    /** True while a write is in flight, so a second tap cannot double-write. */
    private var busy = false

    init {
        addButton.setOnClickListener { add() }
        // The model field itself declares `imeOptions=actionDone`
        // (`fragment_settings.xml`), so its action key is the write's other
        // door: the pair leaves the phone the same way the button sends it,
        // and the keyboard closes behind it. An action that is not the one
        // the field declares stays unhandled.
        modelInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            add()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(modelInput.windowToken, 0)
            true
        }
    }

    /** Reads the map and paints the card. */
    fun start() {
        error.visibility = View.GONE
        summary.text = context.getString(R.string.model_alias_loading)
        scope.launch {
            when (val result = withContext(Dispatchers.IO) { api.modelAliases() }) {
                is ApiClient.Result.Ok -> render(modelAliasRows(result.body))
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
    internal fun render(rows: List<ModelAliasRow>) {
        this.rows = rows
        error.visibility = View.GONE
        summary.text = context.resources.getQuantityString(R.plurals.model_alias_summary, rows.size, rows.size)
        list.removeAllViews()
        empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        // Both writes are held while one is running: the add button, and the
        // remove of any row still on screen from before the write started.
        addButton.isEnabled = !busy
        rows.forEach { row -> list.addView(rowView(row)) }
    }

    /**
     * Shows the gateway's own reason the read did not answer, beside the rows
     * already painted: a write that succeeded and then failed its re-read
     * leaves the map it just changed on screen, so the operator sees the
     * state they acted on - and only the summary blanks.
     */
    internal fun renderError(reason: String) {
        error.text = context.getString(R.string.model_alias_error, reason)
        error.visibility = View.VISIBLE
        summary.text = ""
    }

    /** One pair: the alias a client sends, the model it resolves to, its remove. */
    private fun rowView(row: ModelAliasRow): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(0, pad / 2, 0, pad / 2)
            addView(TextView(context).apply {
                text = context.getString(R.string.model_alias_row_format, row.alias, row.model)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(MaterialButton(context, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = context.getString(R.string.model_alias_remove)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                // A row painted while a write is running carries a button that
                // cannot be pressed: the map is about to be replaced by the
                // re-read that follows the write.
                isEnabled = !busy
                setOnClickListener { confirmRemove(row) }
            })
        }
    }

    /**
     * Asks before the remove, then removes and re-reads.
     *
     * Removing is recoverable - adding the pair back is the same one write
     * this card already offers - but it breaks a client until it is put back,
     * so the alias is named and the confirmation is asked. The re-read is the
     * real proof: the gateway answers `{"success":true}` either way, and a
     * row that stayed is the only visible answer for an alias it did not have.
     */
    private fun confirmRemove(row: ModelAliasRow) {
        if (busy) return
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.model_alias_remove_title)
            .setMessage(context.getString(R.string.model_alias_remove_message, row.alias))
            .setPositiveButton(R.string.model_alias_remove) { _, _ -> remove(row) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Adds the pair in the two fields, then re-reads so the map shows it. */
    private fun add() {
        if (busy) return
        val alias = aliasInput.text.toString().trim()
        val model = modelInput.text.toString().trim()
        busy = true
        addButton.isEnabled = false
        // The row buttons stay inert too: render() reads `busy`, and the map
        // they came from is being rewritten by this very call.
        render(rows)
        status.text = context.getString(R.string.model_alias_adding)
        scope.launch {
            val result = withContext(Dispatchers.IO) { api.setModelAlias(model, alias) }
            busy = false
            // A blank half never leaves the app: setAliasBody refuses it, and
            // the gateway's own 400 sentence is what the status line shows.
            status.text = if (result is ApiClient.Result.Ok) {
                aliasInput.text.clear()
                modelInput.text.clear()
                context.getString(R.string.model_alias_add_done, alias, model)
            } else {
                context.getString(R.string.model_alias_action_failed, reasonOf(result))
            }
            render(rows)
            start()
        }
    }

    private fun remove(row: ModelAliasRow) {
        if (busy) return
        busy = true
        addButton.isEnabled = false
        render(rows)
        status.text = context.getString(R.string.model_alias_removing)
        scope.launch {
            val result = withContext(Dispatchers.IO) { api.deleteModelAlias(row.alias) }
            busy = false
            status.text = if (result is ApiClient.Result.Ok) {
                context.getString(R.string.model_alias_remove_done, row.alias)
            } else {
                context.getString(R.string.model_alias_action_failed, reasonOf(result))
            }
            render(rows)
            start()
        }
    }
}

/** One alias→model pair, keyed the way the gateway's `modelAliases` map carries it. */
internal data class ModelAliasRow(val alias: String, val model: String)

/**
 * Parses the alias map off `GET /api/models/alias`'s `{"aliases":{...}}`.
 *
 * An absent `aliases` key and an empty one both answer an empty list: the
 * gateway writes the envelope on every answer, but a body that lost the key
 * must read as "no alias is set" rather than as a failed parse, because an
 * empty map is a state the operator can be in and a throw would leave the
 * card blank with no explanation. A blank alias or a blank model is dropped
 * for the same reason: the gateway resolves an alias by exact key, so a
 * pair with an empty half is one no client can ever call.
 *
 * Sorted by alias, which is also the wire order: Go's `encoding/json`
 * marshals a map with its keys sorted, so the list this returns is the
 * order the gateway wrote and not an order this app invented.
 */
internal fun modelAliasRows(body: JSONObject): List<ModelAliasRow> {
    val aliases = body.optJSONObject("aliases") ?: return emptyList()
    val rows = ArrayList<ModelAliasRow>(aliases.length())
    for (alias in aliases.keys()) {
        val model = aliases.optString(alias)
        if (alias.isNotEmpty() && model.isNotEmpty()) rows.add(ModelAliasRow(alias, model))
    }
    return rows.sortedBy { it.alias }
}