package go.ninerouter.app

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The dashboard's settings, edited natively.
 *
 * Built in code rather than XML because the field list is the dashboard's own:
 * 69 writable keys, several of them nested objects, and a layout resource per
 * screen would have to be re-declared every time a key is added upstream. The
 * tradeoff is that this file carries the row-construction the XML used to, so
 * the helpers are shared and a new category is a call to [category] plus rows.
 *
 * The dashboard remains the source of truth. [DashboardSettingsStore.save]
 * reads the stored row before writing, so an edit made here lands on top of
 * whatever the dashboard last wrote, and a field this screen does not render is
 * never dropped by it. There is no local cache to reconcile and no last-writer
 * conflict to resolve: a save is a round trip, not a merge of two histories.
 */
class DashboardSettingsSection(
    private val activity: Context,
    private val scope: CoroutineScope,
    private val store: DashboardSettingsStore,
    /**
     * Where the Save/Discard bar goes.
     *
     * A slot outside the ScrollView rather than a sibling of the rows: the
     * rows are 69 of them inside a scrolling column, and a bar at the end of
     * that column is only reachable after scrolling past all of them. The
     * operator changes a field at the top and the one control that commits it
     * has to be on screen without hunting.
     */
    private val barHost: LinearLayout?,
    /**
     * Where the security rows go.
     *
     * A slot at the top of the Settings screen, inside the password card,
     * rather than at the end of this form. Security is what the operator
     * reaches for first; the tail of a 60-row form is where a require-login
     * switch goes to be forgotten. The rows still write through the same
     * [editors]/[initials] delta and the same save bar, so there is exactly
     * one way a change reaches the gateway and one bar that says a change is
     * pending — only the drawing surface moves.
     */
    private val securityHost: LinearLayout?,
) {
    private val container = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    /** The screen's working copy. A save writes only what differs from it. */
    private var settings = DashboardSettings()

    /** True while [reload] is in flight, so a second tap cannot double-write. */
    private var busy = false

    /** The sticky Save/Discard bar, built with the form. */
    private lateinit var saveBar: View
    private lateinit var saveButton: Button
    private lateinit var discardButton: Button
    private val editors = mutableMapOf<String, Editor>()
    /** What each row was showing when it was built, keyed like [editors]. */
    private val initials = mutableMapOf<String, Any?>()

    val view: View get() = container

    /**
     * Whether the Save/Discard bar is showing.
     *
     * The only signal on this screen that something differs from the gateway,
     * and the thing a test can read without reaching into the rows: the
     * toggles are built in code rather than a layout, so they carry no ids
     * to look up.
     */
    fun saveBarVisibility(): Int = saveBar.visibility

    /**
     * The form's boolean rows, in the order they were added.
     *
     * Exposed for the save-bar test: a switch built in code has no id to look
     * up, and the bar is what the test reads the change through.
     */
    val checkboxes: List<com.google.android.material.materialswitch.MaterialSwitch>
        get() {
            val found = mutableListOf<com.google.android.material.materialswitch.MaterialSwitch>()
            fun scan(view: android.view.View) {
                when (view) {
                    is com.google.android.material.materialswitch.MaterialSwitch -> found += view
                    is android.view.ViewGroup -> for (i in 0 until view.childCount) scan(view.getChildAt(i))
                }
            }
            // The rows may be drawn into the security slot at the top of the
            // screen rather than into the form's own container; read both.
            scan(container)
            scan(securityTarget())
            return found
        }

    /**
     * Re-reads the stored settings and builds the screen.
     *
     * On failure the screen is not built: an empty form saved back would send
     * every field as unset, which the server would read as "clear these". The
     * operator sees the reason and the fields keep their last known values.
     */
    fun start() {
        scope.launch {
            busy = true
            // The status line is attached to the security slot before the load
            // resolves, so the failure path has somewhere to write. Adding it
            // only in [build] left a failed load with no visible reason at all.
            // It goes to the security slot and not to this class's own
            // container: the rows the message describes are the ones on the
            // Settings screen, and the container holds nothing but the rows
            // [build] would have added - so a line left there is a line beside
            // an empty gap. The guard is for [reload]: the view is already
            // attached from the previous pass, and addView on a child with a
            // parent throws.
            if (statusView.parent == null) securityTarget().addView(statusView)
            val loaded = withContext(Dispatchers.IO) { store.load() }
            busy = false
            if (loaded == null) {
                status(activity.getString(R.string.ds_load_failed))
                return@launch
            }
            settings = loaded
            build()
            status(null)
        }
    }

    /** Re-reads from the gateway, discarding unsaved edits. */
    fun reload() {
        start()
    }

    /**
     * Builds the form from a known baseline, synchronously.
     *
     * Test-only: [start] loads over IO inside a coroutine, so a Robolectric test
     * cannot observe the rows without either a looper pump or this. The save bar
     * under test is a pure function of the delta, so running the build once with
     * a baseline the test chose exercises the same code the operator's load hits
     * without the round trip.
     */
    internal fun showForTest(baseline: DashboardSettings) {
        settings = baseline
        build()
    }

    /**
     * Saves every field the operator changed.
     *
     * A field left as it was built is not sent: the PUT body is the delta, and
     * a write that carries nothing changed is a round trip that can only fail.
     * Values are read back from the editors rather than from [settings], so
     * the comparison is against what the operator actually sees.
     */
    fun save() {
        if (busy) return
        scope.launch {
            busy = true
            val changes = deltaOf(
                editors.map { (key, editor) -> key to editor.read() },
                initials,
            )
            busy = false
            if (changes.isEmpty()) {
                status(activity.getString(R.string.ds_save_nothing))
                return@launch
            }
            busy = true
            val result = withContext(Dispatchers.IO) { store.save(changes) }
            busy = false
            when {
                result.isSuccess -> {
                    settings = result.getOrThrow()
                    status(activity.getString(R.string.ds_save_done))
                    // The gateway's answer is the new baseline. Without the
                    // re-snapshot every editor kept comparing against the
                    // values it was built with, so the bar stayed up after each
                    // successful save — offering to write a delta that had just
                    // been written — until a reload threw the edits away.
                    editors.forEach { (key, editor) -> initials[key] = editor.initial() }
                    refreshSaveBar()
                }
                else -> status(
                    activity.getString(R.string.ds_save_failed, result.exceptionOrNull()?.message ?: ""),
                )
            }
        }
    }

    /** One control bound to one dashboard setting key. */
    private interface Editor {
        /** The value to send, or `null` when the field is unset. */
        fun read(): Any?
        /** The control itself, added to the row by the caller. */
        fun view(): View
        /**
         * What the control was showing when the screen was built.
         *
         * Not the same as the stored setting: a dropdown whose value is unset
         * falls back to its first option so the operator sees a concrete value
         * rather than an empty field, and that fallback is a display default
         * rather than something to save. Comparing against [initial] is what
         * keeps such a row out of the save bar until the operator actually
         * picks something.
         */
        fun initial(): Any? = read()
        // There is no `onChange` here on purpose. Each control calls
        // `refreshSaveBar()` from its own change listener, at the point where
        // the change happens; an interface-level callback was declared once
        // and never invoked by the row, which is what made the whole form
        // unsaveable.
    }

    /**
     * The one line that says what the last load or save did.
     *
     * A view rather than a [Toast]: every message this class emits is about a
     * form the operator is looking at, and a load failure is the one that must
     * not vanish - the form is empty when it fails, so a toast that disappears
     * leaves a blank screen with no stated reason. Kept in the container so it
     * scrolls with the rows it describes.
     */
    private val statusView = TextView(activity).apply {
        textSize = 13f
        setTextColor(attrColor(android.R.attr.textColorSecondary))
        visibility = View.GONE
        // GONE must measure as nothing: a hidden line that still carries its
        // padding leaves a gap above the first row it precedes, and on the
        // security slot that gap sits between the password card's last control
        // and "Require login" - the row the operator came to the card to read.
        setPadding(4.dp, 4.dp, 4.dp, 4.dp)
    }
    private fun status(message: String?) {
        statusView.text = message.orEmpty()
        statusView.visibility = if (message.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    // --- Layout helpers -------------------------------------------------

    private fun category(title: String, subtitle: String? = null) {
        val headerView = header(title, subtitle)
        container.addView(headerView)
    }

    private fun header(title: String, subtitle: String?): View {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = cardParams()
            setPadding(16.dp, 16.dp, 16.dp, 16.dp)
        }
        box.addView(TextView(activity).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(attrColor(android.R.attr.textColorPrimary))
        })
        if (subtitle != null) {
            box.addView(TextView(activity).apply {
                text = subtitle
                textSize = 12f
                setTextColor(attrColor(android.R.attr.textColorSecondary))
            })
        }
        return box
    }

    /** A labelled row: title, optional description, and the control itself. */
    private fun row(
        key: String,
        title: String,
        description: String? = null,
        editor: Editor
    ): View {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // Only the two Require login / Require API key rows go through here,
            // so this spacing is theirs. The gap between them is 12dp, half of
            // what it was: the two rows' padding (6dp each) meets in the middle
            // with no outer margin in between. The first row's top gap comes
            // from its own margin, and the last row's bottom gap from the
            // 12dp margin the security slot already carries in the layout, so
            // this pair reads as one stack rather than two loose groups.
            layoutParams = securityRowParams()
            setPadding(0.dp, 6.dp, 0.dp, 6.dp)
        }
        // Title and subtitle stack in the left column; the toggle sits level
        // with them in the right column, so the row reads title/subtitle on one
        // side and its control beside it rather than a control stacked below.
        val textColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { weight = 1f }
        }
        box.addView(textColumn)
        val titleView = TextView(activity).apply {
            text = title
            // 14sp regular, matching `textAppearanceBodyMedium` on the
            // auto-login label above this row on the same card. This title
            // was BOLD while the auto-login label beside it was regular, so
            // two rows of the same reading level printed at different weights
            // and the security pair looked like headings for something below.
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.NORMAL)
            setTextColor(attrColor(android.R.attr.textColorPrimary))
        }
        textColumn.addView(titleView)
        if (description != null) {
            // A TextView, not a bare View, so the 4dp gap below the title goes
            // on the TextView's own layout params — setting `topMargin` on the
            // view itself does not compile, and the gap would silently vanish
            // otherwise.
            val hintView = TextView(activity).apply {
                text = description
                // 12sp and a 4dp gap below the title, both matching the
                // auto-login hint two rows up on the same card
                // (`auto_login_hint` in fragment_settings.xml uses
                // `textAppearanceBodySmall` and `layout_marginTop="4dp"`).
                // This row's hint used to be an ad-hoc 11f with no gap, so the
                // pair read as one cramped line next to the switch, and the four
                // controls on this card did not share a type scale.
                textSize = 12f
                setTextColor(attrColor(android.R.attr.textColorSecondary))
            }
            textColumn.addView(
                hintView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = 4.dp },
            )
        }
        // The toggle is the row's own control, placed beside the text. No
        // spacer between: the row is one compact line, not a stacked form.
        box.addView(editor.view())
        editors[key] = editor
        // Snapshot of what the row was showing, taken once: the save bar
        // compares against this rather than against the stored setting, because
        // a dropdown whose value is unset shows its first option as a display
        // default and that is not a change to write.
        initials[key] = editor.initial()
        return box
    }

    private fun cardParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = 12.dp; bottomMargin = 12.dp }

    /**
     * Row spacing for the Require login / Require API key rows. These two are a
     * single group with the auto-login switch on this card — the operator reads
     * all three together — so they take the same gap the card's other controls
     * take rather than the 12dp/12dp card gap that separates distinct cards.
     * The bottom margin is zero: it is the padding of the row *below* that closes
     * the gap, and stacking both doubled it.
     */
    private fun securityRowParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = 6.dp; bottomMargin = 0.dp }

    private fun attrColor(attr: Int): Int {
        val typed = activity.obtainStyledAttributes(intArrayOf(attr))
        val color = typed.getColor(0, 0xFF000000.toInt())
        typed.recycle()
        return color
    }

    private val Int.dp: Int get() = (this * activity.resources.displayMetrics.density).toInt()

    // --- Controls -------------------------------------------------------

    private fun checkbox(
        initial: Boolean?,
        label: String,
        onChange: (Boolean) -> Unit
    ): Editor {
        // A switch, not a checkbox: the dashboard's own Display preference row
        // on the same screen is a MaterialSwitch, and a row that flips the same
        // kind of value with a different widget read as a second design system.
        // The 48dp minHeight is the thumb's touch target.
        val sw = com.google.android.material.materialswitch.MaterialSwitch(activity).apply {
            isChecked = initial == true
            minHeight = 48.dp
            // The switch is built in code, so it carries no layout attributes
            // and no id: the XML route SwitchLabelForScanTest guards - text,
            // contentDescription, or a labelFor pointing at the control - is
            // closed to it. The row's own title is the name, and without it
            // carried onto the control TalkBack announced "switch, off" with no
            // field name on the one screen where the field name is the point.
            contentDescription = label
        }
        sw.setOnCheckedChangeListener { _, checked ->
            onChange(checked)
            // The bar is what tells the operator there is something to save,
            // and it is the only such signal on this screen. It used to be
            // refreshed from an `Editor.onChange` callback that the row never
            // invoked, so a toggled switch changed the widget and nothing
            // else: no bar, no save, and the setting was lost on the next
            // reload. Refreshing here is what closes that hole.
            refreshSaveBar()
        }
        return object : Editor {
            override fun read() = sw.isChecked
            override fun view() = sw
        }
    }

    // --- Build ----------------------------------------------------------
    private fun build() {
        container.removeAllViews()
        // The security slot is emptied too, but the status line is taken out
        // first and re-attached afterwards: removeAllViews would otherwise
        // drop it, and a rebuild would leave the form with no place to put its
        // own message - the failure would be silent, which is the one thing
        // this line exists to prevent.
        val target = securityTarget()
        if (statusView.parent != null) target.removeView(statusView)
        target.removeAllViews()
        editors.clear()
        initials.clear()
        target.addView(statusView)

        // --- Security ----------------------------------------------------
        // The only rows this form carries. Drawn into [securityHost] at the top
        // of the Settings screen, but edited and saved exactly like the rest of
        // the form: same [editors] map, same [initials] snapshot, same bar.
        // The first row's own margin is dropped rather than halved: the gap it
        // sat in was measured above the slot, between the password card's last
        // control and this row, and the request was to close it - a 6dp top gap
        // plus the row's 6dp padding read as a 12dp break in a group that is
        // supposed to look like one stack. The row below keeps its margin, so
        // the pair stays separated by the same 12dp it always had.
        target.addView(row("requireLogin", activity.getString(R.string.ds_require_login),
            activity.getString(R.string.ds_hint_require_login),
            checkbox(settings.requireLogin, activity.getString(R.string.ds_require_login)) { }))
        (target.getChildAt(target.childCount - 1).layoutParams as LinearLayout.LayoutParams)
            .topMargin = 0
        target.addView(row("requireApiKey", activity.getString(R.string.ds_require_api_key),
            activity.getString(R.string.ds_hint_require_api_key),
            checkbox(settings.requireApiKey, activity.getString(R.string.ds_require_api_key)) { }))

        buildSaveBar()
    }

    /** Where the security rows draw. Falls back to the form's own container. */
    private fun securityTarget(): LinearLayout = securityHost ?: container

    /**
     * The Save/Discard bar, shown only when something differs from the gateway.
     *
     * Sticky because it sits at the bottom of the screen rather than at the
     * bottom of the form: 69 rows scroll past a button placed after them, and
     * an operator who edited a field near the top would have to scroll back
     * down to save it. The two verbs are the only ones here - a Reload that
     * silently discarded edits was the reason the bar exists at all - so
     * Discard is named rather than left as "reload".
     */
    private fun buildSaveBar() {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 12.dp; bottomMargin = 12.dp }
            visibility = View.GONE
            setPadding(16.dp, 8.dp, 16.dp, 8.dp)
        }
        saveBar = bar
        val buttonParams = LinearLayout.LayoutParams(
            0,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { weight = 1f }
        saveButton = Button(activity).apply {
            text = activity.getString(R.string.ds_action_save)
            layoutParams = buttonParams
            setOnClickListener { save() }
        }
        discardButton = Button(activity).apply {
            text = activity.getString(R.string.ds_action_discard)
            layoutParams = LinearLayout.LayoutParams(buttonParams).apply {
                marginStart = 8.dp
            }
            setOnClickListener { confirmDiscard() }
        }
        bar.addView(saveButton)
        bar.addView(discardButton)
        // The bar is re-attached on every build, so a rebuild must not stack a
        // second copy: a view that already has a parent throws on addView.
        (bar.parent as? android.view.ViewGroup)?.removeView(bar)
        (barHost ?: container).addView(bar)
    }
    /**
     * Asks before throwing edits away.
     *
     * The confirmation is not ceremony: the form is the only place an unsaved
     * edit exists, so discarding is unrecoverable. Saying what is being
     * discarded - how many fields - is what lets the operator decide, rather
     * than discovering afterwards that they agreed to more than they thought.
     */
    private fun confirmDiscard() {
        val count = dirtyCount()
        if (count == 0) return
        MaterialAlertDialogBuilder(activity)
            .setMessage(activity.resources.getQuantityString(R.plurals.ds_discard_message, count, count))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.ds_action_discard) { _, _ -> discard() }
            .show()
    }
    /** Re-reads from the gateway, dropping the edits. */
    private fun discard() {
        reload()
    }
    /**
     * How many fields currently differ from what the screen was built with.
     *
     * Compared against [initials], not against the stored setting: a dropdown
     * whose value is unset shows its first option as a display default, and
     * counting that default as a change would put the save bar up on a screen
     * the operator has not touched.
     */
    private fun dirtyCount(): Int = deltaOf(
        editors.map { (key, editor) -> key to editor.read() },
        initials,
    ).size

    /**
     * Shows or hides the sticky bar from the current delta.
     *
     * Called after a build, after a save, and by any control that reports a
     * change through [Editor.onChange]. The bar appearing is the only signal
     * that there is something to save, so it must not lag a keystroke.
     */
    private fun refreshSaveBar() {
        if (!::saveBar.isInitialized) return
        val dirty = dirtyCount() > 0
        saveBar.visibility = if (dirty) View.VISIBLE else View.GONE
    }
}

internal fun deltaOf(
    current: List<Pair<String, Any?>>,
    initials: Map<String, Any?>,
): Map<String, Any?> = buildMap {
    current.forEach { (key, value) ->
        if (value != initials[key]) put(key, value)
    }
}
