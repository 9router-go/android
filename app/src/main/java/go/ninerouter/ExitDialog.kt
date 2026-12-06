package go.ninerouter.app

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment

/**
 * The exit-choice modal, the native counterpart of the dashboard's
 * "leave or keep running" prompt.
 *
 * Why a dialog and not just `finish()`: the gateway is a service, and closing
 * the screen says nothing about whether it should keep running. A back press on
 * Home meant "I am done for now", but a back press on any other screen means
 * "go back" — so the question is only asked on Home, and the account menu's
 * Exit item always asks it, since there the intent to leave is explicit.
 *
 * The choice travels as a fragment result on [REQUEST_KEY], never as an
 * instance callback field: the framework restores the dialog across a rotation
 * but saves none of its fields, so a callback set on the fresh instance was
 * null on the restored one and the tap did nothing. A result is delivered to
 * the host that re-registers its listener in `onCreate`.
 *
 * A DialogFragment with the non-floating modal theme (see the Changelog and
 * Donate dialogs): the card is centered by the layout, not by a floating
 * window that measures its content.
 */
class ExitDialog : DialogFragment() {

    companion object {
        /** The result key the host listens on. */
        const val REQUEST_KEY = "exit_dialog_result"
        const val KEY_ACTION = "action"
        /** Stop the gateway and leave. */
        const val ACTION_LEAVE = "leave"
        /** Keep the gateway running, close the screen. */
        const val ACTION_BACKGROUND = "background"
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = super.onCreateDialog(savedInstanceState)
        // Non-floating (AppTheme.Modal): the window is a plain full-size
        // frame, so the card's margins come from the centered wrapper in the
        // layout rather than from a floating measurement.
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
    ): View = inflater.inflate(R.layout.dialog_exit, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<Button>(R.id.exit_confirm).setOnClickListener {
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                bundleOf(KEY_ACTION to ACTION_LEAVE),
            )
            dismiss()
        }
        view.findViewById<Button>(R.id.exit_background).setOnClickListener {
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                bundleOf(KEY_ACTION to ACTION_BACKGROUND),
            )
            dismiss()
        }
        view.findViewById<Button>(R.id.exit_cancel).setOnClickListener { dismiss() }
        // The card consumes its own taps (it is clickable); a tap on the
        // scrim dismisses, the same gesture the web's backdrop uses.
        view.findViewById<View>(R.id.exit_scrim).setOnClickListener { dismiss() }
    }
}