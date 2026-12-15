package go.ninerouter.app

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The plan edit sheet the Plans card opens from a row.
 *
 * The plan card lists plans; a row that could not be edited sent the operator
 * to the dashboard for the one thing the card exists to answer. The gateway
 * registered `GET /api/plans/{id}` and `PUT /api/plans/{id}`
 * (`internal/handlers/router.go`) with no caller, and this is that caller.
 *
 * It reads the plan first, then writes: the gateway's PUT is partial, so a
 * field this sheet never shows is left out of the body rather than sent as
 * zero, and a form written from the list row's three columns alone would zero
 * the period, the alert threshold and the model allowlist. Save is disabled
 * until that read lands — a half-read form invites a save that overwrites
 * what was never shown. The write re-reads the list afterwards through
 * [REQUEST_EDIT], the same rule the combo card follows after its own writes:
 * the row the gateway returns is the authoritative one.
 *
 * The two limits and the name are the whole form, and the period, the alert
 * threshold and the allowed models stay on the dashboard's Plans page — a
 * second, thinner editor here would be a second implementation of a dashboard
 * feature (AGENTS.md 4.7).
 *
 * A DialogFragment with the non-floating modal theme the other dialogs use: a
 * rotation recreates it from its arguments and re-reads, rather than leaking a
 * window whose fragment is gone.
 */
class PlanEditSheet : DialogFragment() {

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
    ): View = inflater.inflate(R.layout.dialog_plan_edit, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<View>(R.id.plan_edit_scrim).setOnClickListener { dismiss() }
        val title = view.findViewById<TextView>(R.id.plan_edit_title)
        val subtitle = view.findViewById<TextView>(R.id.plan_edit_subtitle)
        val loading = view.findViewById<TextView>(R.id.plan_edit_loading)
        val error = view.findViewById<TextView>(R.id.plan_edit_error)
        val form = view.findViewById<View>(R.id.plan_edit_scroll)
        val keys = view.findViewById<TextView>(R.id.plan_edit_keys)
        val nameInput = view.findViewById<TextInputEditText>(R.id.plan_edit_name_input)
        val tokensInput = view.findViewById<TextInputEditText>(R.id.plan_edit_tokens_input)
        val rpmInput = view.findViewById<TextInputEditText>(R.id.plan_edit_rpm_input)
        val save = view.findViewById<Button>(R.id.plan_edit_save)

        view.findViewById<Button>(R.id.plan_edit_cancel).setOnClickListener { dismiss() }
        val planId = requireArguments().getString(ARG_ID).orEmpty()

        lifecycleScope.launch {
            val api = DashboardApi(requireContext())
            // The plan first, then its key count: the read the form is drawn
            // from must land before the companion count is worth showing.
            val detail = withContext(Dispatchers.IO) { api.planDetail(planId) }
            val planKeys = withContext(Dispatchers.IO) { api.planKeys(planId) }
            // Same guard as RequestDetailSheet: the read can outlive the view,
            // and `isAdded` is what says this fragment still has a context.
            if (!isAdded) return@launch
            loading.visibility = View.GONE
            if (detail == null) {
                error.setText(R.string.plan_edit_read_error)
                error.visibility = View.VISIBLE
                return@launch
            }
            title.text = detail.name.ifEmpty { detail.id }
            subtitle.text = detail.description
            subtitle.visibility = if (detail.description.isEmpty()) View.GONE else View.VISIBLE
            nameInput.setText(detail.name)
            // A field the gateway omitted is not filled with a zero: the form
            // leaves it blank, and a blank field is left out of the write.
            detail.limitTokens?.let { tokensInput.setText(it.toString()) }
            detail.rpmLimit?.let { rpmInput.setText(it.toString()) }
            // The count the dashboard uses to explain a delete's 409: how many
            // keys would lose their template. A read that did not answer
            // leaves the line out rather than claiming a count of zero.
            if (planKeys != null) {
                keys.text = resources.getQuantityString(R.plurals.plan_edit_keys, planKeys.keys, planKeys.keys)
                keys.visibility = View.VISIBLE
            }
            form.visibility = View.VISIBLE
            save.isEnabled = true
            save.setOnClickListener {
                // A field the operator corrected keeps the error text the
                // click that refused it wrote, and `invalid` reads that stale
                // error - so both fields are cleared first and the parse
                // below re-marks only what is wrong right now.
                tokensInput.error = null
                rpmInput.error = null
                save(
                    planId = planId,
                    name = nameInput.text?.toString()?.trim().orEmpty(),
                    limitTokens = longLimit(tokensInput, getString(R.string.plan_edit_invalid)),
                    rpmLimit = rpmLimit(rpmInput, getString(R.string.plan_edit_invalid)),
                    invalid = tokensInput.error != null || rpmInput.error != null,
                    error = error,
                    save = save,
                )
            }
        }
    }

    private fun save(
        planId: String,
        name: String,
        limitTokens: Long?,
        rpmLimit: Int?,
        invalid: Boolean,
        error: TextView,
        save: Button,
    ) {
        if (name.isEmpty()) {
            Toast.makeText(requireContext(), R.string.plan_edit_name_required, Toast.LENGTH_SHORT).show()
            return
        }
        // A field that carried text the parser refused keeps its error text,
        // which is the reason the click did nothing.
        if (invalid) return
        error.visibility = View.GONE
        save.isEnabled = false
        val api = DashboardApi(requireContext())
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                api.updatePlan(planId, updateBody(name, limitTokens, rpmLimit))
            }
            if (!isAdded) return@launch
            when (result) {
                is ApiClient.Result.Ok -> {
                    Toast.makeText(requireContext(), R.string.plan_edit_saved, Toast.LENGTH_SHORT).show()
                    // HomeFragment re-reads the card: the row the gateway
                    // answers with is the authoritative one, and a row this
                    // sheet predicted could disagree with it.
                    parentFragmentManager.setFragmentResult(REQUEST_EDIT, Bundle.EMPTY)
                    dismiss()
                }
                // The gateway's own words ride beside the sentence: "rate limits must be
                // zero (unlimited) or positive" is the operator's next step, and
                // the form stays open with the values they typed.
                else -> {
                    val why = reasonOf(result)
                    error.text = if (why.isEmpty()) {
                        getString(R.string.plan_edit_save_failed)
                    } else {
                        "${getString(R.string.plan_edit_save_failed)} — $why"
                    }
                    error.visibility = View.VISIBLE
                    save.isEnabled = true
                }
            }
        }
    }

    /**
     * One numeric field as the gateway wants it.
     *
     * Blank is null — the field is left out of the body, which the gateway's
     * partial PUT reads as "keep the stored value". A zero that was typed is
     * kept as zero, because zero is how the gateway spells an unlimited limit.
     * Anything that is neither is marked on the field and refused, so the
     * operator never writes a value the gateway will 400 on.
     *
     * The mark is cleared as soon as the field parses: the save click reads
     * `error != null` as "still invalid", so a corrected field that kept its
     * old error text would make every later click a silent no-op — the sheet
     * unsavable until it is reopened.
     */
    internal fun longLimit(input: TextInputEditText, invalidText: String): Long? {
        val text = input.text?.toString()?.trim().orEmpty()
        input.error = null
        if (text.isEmpty()) return null
        val value = text.toLongOrNull() ?: -1L
        if (value < 0) input.error = invalidText
        return value.takeIf { it >= 0 }
    }

    internal fun rpmLimit(input: TextInputEditText, invalidText: String): Int? {
        val value = longLimit(input, invalidText) ?: return null
        if (value > Int.MAX_VALUE) {
            // rpmLimit's own refusal, over the clear longLimit just wrote:
            // the field carries text the parse accepted and the field cannot
            // hold, so it stays marked until it is corrected.
            input.error = invalidText
            return null
        }
        return value.toInt()
    }

    companion object {
        private const val ARG_ID = "plan_id"

        /** HomeFragment listens for this and re-reads the card after a save. */
        const val REQUEST_EDIT = "plan_edit_saved"

        fun new(id: String): PlanEditSheet = PlanEditSheet().apply {
            arguments = Bundle().apply { putString(ARG_ID, id) }
        }

        /**
         * The body of the write: the name, and only the limits that carry a
         * value.
         *
         * Pure so the test can pin what a blank field and a typed zero do to
         * the wire: an omitted key is the gateway's "leave it alone", and a
         * zero key is the unlimited limit the gateway itself stores.
         */
        internal fun updateBody(name: String, limitTokens: Long?, rpmLimit: Int?): JSONObject =
            JSONObject().put("name", name).apply {
                limitTokens?.let { put("limitTokens", it) }
                rpmLimit?.let { put("rpmLimit", it) }
            }
    }
}