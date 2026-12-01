package go.ninerouter.app

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import org.json.JSONObject

/**
 * The remove-location modal: what to do about a saved database folder
 * before its row goes.
 *
 * Three answers, because there are three different things an operator means
 * when they long-press a row: "stop showing me this", "merge it into what I
 * am using now", and "save a copy before it goes". Only the first used to
 * exist, and its dialog never said which location the active mark would move
 * to - so removing the active row was a blind switch.
 *
 * The folder itself is never deleted: a location the operator picked is
 * theirs, on storage this app does not own, and a row disappearing is
 * undoable in a way an `rm -rf` of a folder they chose is not.
 *
 * A DialogFragment with the non-floating modal theme (see the Exit, Changelog
 * and Donate dialogs): the card is centered by the layout, not by a floating
 * window that measures its content. The three answers were previously
 * `MaterialAlertDialogBuilder.setItems`, and none of them reached the screen -
 * the builder's list was never drawn, so the only control the operator could
 * see was Cancel. Drawn here as rows in a layout instead, so their presence no
 * longer depends on the builder inflating a list.
 */
class RemoveLocationDialog : DialogFragment() {

    companion object {
        private const val ARG_ENTRY = "entry"
        private const val ARG_CAN_MERGE = "canMerge"
        private const val ARG_NEXT_ACTIVE = "nextActive"

        /**
         * Packs the entry as JSON rather than putting it in the fragment's
         * arguments directly: [DataDirEntry] is a plain data class, and the
         * one field whose name differs from the wire (`isContentUri` deserialises
         * from `contentUri`) is exactly the kind that silently reads as `false`
         * when a Parcel round-trip misses it.
         *
         * [canMerge] travels with it because the dialog cannot answer it itself:
         * whether merging is meaningful depends on the *other* entries, which
         * only the caller that read the store can know.
         */
        fun newInstance(
            entry: DataDirEntry,
            canMerge: Boolean,
            nextActiveLabel: String = "",
        ): RemoveLocationDialog =
            RemoveLocationDialog().apply {
                arguments = Bundle().apply {
                    putString(
                        ARG_ENTRY,
                        JSONObject().apply {
                            put("id", entry.id)
                            put("label", entry.label)
                            put("path", entry.path)
                            put("contentUri", entry.isContentUri)
                            put("active", entry.active)
                        }.toString(),
                    )
                    putBoolean(ARG_CAN_MERGE, canMerge)
                    putString(ARG_NEXT_ACTIVE, nextActiveLabel)
                }
            }
    }

    private val entry: DataDirEntry by lazy {
        val raw = requireArguments().getString(ARG_ENTRY).orEmpty()
        val obj = JSONObject(raw)
        DataDirEntry(
            id = obj.optString("id"),
            label = obj.optString("label"),
            path = obj.optString("path"),
            isContentUri = obj.optBoolean("contentUri"),
            active = obj.optBoolean("active"),
        )
    }

    private val canMerge: Boolean by lazy {
        requireArguments().getBoolean(ARG_CAN_MERGE, false)
    }

    /**
     * The row the active mark will fall to once this one is gone, named in the
     * message: an operator removing the active row is switching the gateway
     * whether they meant to or not, and should not have to guess where it
     * lands. Empty when the caller has no replacement to name.
     */
    private val nextActiveLabel: String by lazy {
        requireArguments().getString(ARG_NEXT_ACTIVE, "").orEmpty()
    }

    /** "Remove from the list, keep the folder" - the row goes, the data stays. */
    var onRemove: (() -> Unit)? = null

    /** "Merge into the active location, then remove" - the row goes after the copy. */
    var onMerge: (() -> Unit)? = null

    /** "Export a backup, then remove" - the picker runs, the row goes after the archive. */
    var onExport: (() -> Unit)? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        // Non-floating (AppTheme.Modal): the window is a plain full-size
        // frame, so the card's margins come from the centered wrapper in
        // the layout rather than from a floating measurement.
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
    ): View = inflater.inflate(R.layout.dialog_remove_location, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // The two-part message is the active case only, and its second half is
        // a separate view so the layout never has to guess whether the text
        // block is one paragraph or two.
        val message = if (entry.active) {
            requireContext().getString(R.string.data_dir_remove_active, entry.displayLabel())
        } else {
            requireContext().getString(R.string.data_dir_remove_inactive, entry.displayLabel())
        }
        view.findViewById<TextView>(R.id.remove_title).text =
            requireContext().getString(R.string.data_dir_remove_title)
        // The two-part message is the active case only, and its second half is
        // a separate view so the layout never has to guess whether the text
        // block is one paragraph or two.
        val body =
            if (entry.active && nextActiveLabel.isNotEmpty()) {
                "$message\n\n${requireContext().getString(R.string.data_dir_remove_next, nextActiveLabel)}"
            } else {
                message
            }
        view.findViewById<TextView>(R.id.remove_message).text = body

        // Merge only makes sense when there is somewhere to merge into and the
        // row is not the only one on the screen. Hidden rather than disabled: a
        // dead row is a control the operator cannot act on and cannot dismiss.
        view.findViewById<TextView>(R.id.remove_option_merge).visibility =
            if (canMerge) View.VISIBLE else View.GONE

        view.findViewById<TextView>(R.id.remove_option_keep).setOnClickListener {
            onRemove?.invoke()
            dismiss()
        }
        view.findViewById<TextView>(R.id.remove_option_merge).setOnClickListener {
            onMerge?.invoke()
            dismiss()
        }
        view.findViewById<TextView>(R.id.remove_option_export).setOnClickListener {
            onExport?.invoke()
            dismiss()
        }
        view.findViewById<Button>(R.id.remove_cancel).setOnClickListener { dismiss() }
        view.findViewById<View>(R.id.remove_scrim).setOnClickListener { dismiss() }
    }
}