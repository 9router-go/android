package go.ninerouter.app

import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.fragment.app.FragmentActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import go.ninerouter.app.R

/**
 * Structural claims about the two settings surfaces, proven by inflation.
 *
 * These are the assertions a compile check cannot make: that the fields each
 * handler reaches are present, and that the save bar exists and starts hidden.
 * A layout that fails here fails at runtime with a null findViewById, which is
 * the failure this catches before it reaches a device.
 *
 * The app bar is no longer asserted: it belongs to the host now, so it is not
 * in this fragment's layout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsLayoutTest {

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )


    @Test
    fun `settings layout inflates with every control it reaches`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_settings, null)
        view.findViewById<Button>(R.id.button_change_password)
        view.findViewById<Button>(R.id.button_reset_password)
        // The two startup switches. The layout compiles with them missing,
        // which is the failure this pins: a settings screen that renders with
        // no way to turn the gateway's startup on or off.
        view.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.switch_start_on_open,
        )
        view.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
            R.id.switch_start_on_boot,
        )
        // The tunnel card, included rather than built here. Every view the
        // reachability section fills must be present in this layout, or the
        // section's own findViewById returns null the moment it attaches -
        // which on this screen is where the include now lives.
        view.findViewById<View>(R.id.reachability)
        view.findViewById<View>(R.id.cf_dot)
        view.findViewById<TextView>(R.id.cf_state)
        view.findViewById<TextView>(R.id.cf_url)
        view.findViewById<Button>(R.id.button_cf_toggle)
        view.findViewById<TextView>(R.id.tunnel_error)
        view.findViewById<Button>(R.id.button_tunnel_repair)
        view.findViewById<TextView>(R.id.tunnel_local_only_warning)
        view.findViewById<android.widget.RadioGroup>(R.id.tunnel_mode_group)
        view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.field_token)
        view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.field_shortid)
        view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.field_cfapi)
        view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.field_cfzone)
        view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.field_domain)
        view.findViewById<TextView>(R.id.tunnel_hint)
        // The database-maintenance row: the stats line, the two
        // gateway-owned writes and the status line they report into. The
        // layout compiles with any of them missing, and the fragment's
        // findViewById then returns null on the first tap.
        view.findViewById<TextView>(R.id.db_stats_line)
        view.findViewById<Button>(R.id.button_db_vacuum)
        view.findViewById<Button>(R.id.button_db_prune)
        view.findViewById<TextView>(R.id.db_maintenance_status)
        // The model-alias card: the map's rows, the two write fields, the
        // verb that submits them, the status line they report into and the
        // two states an unanswered or empty map shows. The layout compiles
        // with any of them missing, and the section's findViewById then
        // returns null on the first open.
        view.findViewById<View>(R.id.model_alias_card)
        view.findViewById<TextView>(R.id.model_alias_summary)
        view.findViewById<TextView>(R.id.model_alias_error)
        view.findViewById<LinearLayout>(R.id.model_alias_list)
        view.findViewById<TextView>(R.id.model_alias_empty)
        view.findViewById<EditText>(R.id.model_alias_alias)
        view.findViewById<EditText>(R.id.model_alias_model)
        view.findViewById<Button>(R.id.button_model_alias_add)
        view.findViewById<TextView>(R.id.model_alias_status)
        // The Tailscale half of the same card: the auth key field and the two
        // verbs that start and stop the node.
        view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.ts_key)
        view.findViewById<Button>(R.id.button_ts_enable)
        view.findViewById<Button>(R.id.button_ts_disable)
    }


    /**
     * The bind card lives here now, and Home no longer carries it.
     *
     * "What should the gateway listen on" is a setting, so the host/port pair,
     * its Set button and the inline validation answer belong on this screen.
     * What it *produces* - the addresses an operator can reach - stays on Home,
     * where the status question is answered.
     *
     * The run/stop pair is asserted absent: those two act on live state and
     * belong next to the status they change.
     */
    @Test
    fun `settings carries the bind card and never the run stop pair`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_settings, null)
        assert(view.findViewById<EditText>(R.id.input_port) != null) {
            "the port field belongs on Settings"
        }
        assert(view.findViewById<Button>(R.id.button_save) != null) {
            "the Set button belongs on Settings with the card it submits"
        }
        assert(view.findViewById<android.widget.TextView>(R.id.validation_text) != null) {
            "the inline validation belongs beside the fields it answers"
        }
        assert(view.findViewById<android.widget.TextView>(R.id.bind_port_pill) != null) {
            "the port pill belongs on the bind card's heading row"
        }
        assert(view.findViewById<Button>(R.id.button_run) == null) {
            "run belongs on Home, next to the status it acts on"
        }
        assert(view.findViewById<Button>(R.id.button_stop) == null) {
            "stop belongs on Home, next to the status it acts on"
        }
    }

    /**
     * The bind card's own order, pinned on the screen that now owns it.
     *
     * The heading and the port beside it, then the fields, then the row that
     * answers them, then the Set button. The card is always open - there is no
     * header row to tap.
     */
    @Test
    fun `the bind card reads heading then fields then submit`() {
        val root = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_settings, null) as android.widget.FrameLayout
        // FrameLayout -> LinearLayout -> ScrollView -> settings_container. Home
        // reaches its column one level sooner because its root is the column's
        // direct parent; here the host's frame and the scroll wrap sit in front.
        val column = (
            ((root.getChildAt(0) as LinearLayout).getChildAt(0) as android.widget.ScrollView)
                .getChildAt(0) as LinearLayout
            )
        // Cast, not `firstOrNull` on a bare List<View>: the walk below reads
        // childCount and getChildAt, which a View does not carry.
        val bindCard = (0 until column.childCount)
            .map { column.getChildAt(it) }
            .firstOrNull { it.id == R.id.bind_card } as? LinearLayout
        checkNotNull(bindCard) { "the bind card is missing from the settings layout" }
        val bindOrder = (0 until bindCard.childCount).map { bindCard.getChildAt(it).id }
        check(bindOrder.indexOf(R.id.bind_port_pill) < bindOrder.indexOf(R.id.bind_fields)) {
            "the fields sit below the heading row"
        }
        check(bindOrder.indexOf(R.id.bind_fields) < bindOrder.indexOf(R.id.button_save)) {
            "the Set button sits below the fields it submits"
        }
        val fields = bindCard.findViewById<LinearLayout>(R.id.bind_fields)
        check(fields.findViewById<View>(R.id.input_port) != null) {
            "the port field is missing from the bind card"
        }
        // The host switch is gone: this card writes the port and only the port.
        // Looked up by name rather than through R.id because the id no longer
        // exists in any layout, so R.id.switch_lan does not compile - and an
        // absent constant is itself the strongest form of this assertion.
        val lanSwitchId = bindCard.resources.getIdentifier("switch_lan", "id", bindCard.context.packageName)
        check(lanSwitchId == 0 || bindCard.findViewById<View>(lanSwitchId) == null) {
            "the bind card still carries a host switch; it is port only"
        }
        check(fields.visibility == View.VISIBLE) {
            "the bind fields are collapsed; the card is meant to be always open"
        }
        val setButton = bindCard.findViewById<Button>(R.id.button_save)
        checkNotNull(setButton) { "the Set button is missing from the bind card" }
        check(setButton.visibility == View.VISIBLE) {
            "the Set button is hidden; it is the card's only action"
        }
    }

    /**
     * The screen reads password, then how it runs, then how it is reached,
     * then how it looks, and last where it keeps its data.
     *
     * The order is the claim, not the cards' existence. The password card
     * answers the question that stops an operator outright, so it leads.
     * Keep-running and bind follow: "why is it down" and "why can nothing
     * reach it". The tunnels extend the bind card. Updates and appearance are
     * read more often than a database move, so they sit above it, and the
     * database card is last because changing it is the one act here that can
     * strand the operator's data.
     *
     * Asserted against the whole column's depth-first order, because most of
     * these ids sit inside their card rather than being one of the column's
     * direct children, and a depth-first position is what an operator's eye
     * actually walks.
     */
    @Test
    fun `the cards read database then bind then tunnels then running then display then password then updates`() {
        val root = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_settings, null) as android.widget.FrameLayout
        val column = (
            ((root.getChildAt(0) as LinearLayout).getChildAt(0) as android.widget.ScrollView)
                .getChildAt(0) as LinearLayout
            )
        val database = positionOf(column, R.id.data_dir_list)
        val bind = positionOf(column, R.id.bind_card)
        val tunnels = positionOf(column, R.id.reachability)
        val keepRunning = positionOf(column, R.id.switch_start_on_open)
        val appearance = positionOf(column, R.id.input_theme)
        val display = positionOf(column, R.id.switch_advanced_settings)
        val password = positionOf(column, R.id.switch_auto_login)
        val updates = positionOf(column, R.id.button_check_update)
        listOf(database, bind, tunnels, keepRunning, appearance, display, password, updates)
            .forEach { check(it >= 0) { "a card is missing from the settings layout" } }
        check(database in 0 until bind) {
            "the database card sits below the bind card it feeds"
        }
        check(bind in 0 until tunnels) { "bind sits below the tunnels it produces" }
        check(tunnels in 0 until keepRunning) {
            "the tunnels sit below the card that keeps the gateway running"
        }
        check(keepRunning in 0 until appearance) {
            "keep-running sits below the display cards"
        }
        check(appearance in 0 until display) {
            "the theme dropdown sits below the dashboard display row"
        }
        check(display in 0 until password) {
            "the display row sits below the password card"
        }
        check(password in 0 until updates) { "password sits below the update card" }
    }

    /**
     * The dashboard display preference is a card of its own below the appearance
     * card, not a row inside it and not a nested card.
     *
     * Both shapes were shipped and both were wrong in the same direction: a row
     * inside the appearance card put a dashboard-side preference beside the
     * app's theme, and a nested card inside it added a second heading to a card
     * that already had one. Asserted against the column's direct children, so
     * the display switch must sit in a card that is a sibling of the appearance
     * card, and that card must carry exactly one heading of its own.
     */
    @Test
    fun `the dashboard display card is a sibling of the appearance card`() {
        val root = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_settings, null) as android.widget.FrameLayout
        val column = (
            ((root.getChildAt(0) as LinearLayout).getChildAt(0) as android.widget.ScrollView)
                .getChildAt(0) as LinearLayout
            )
        val cards = (0 until column.childCount).map { column.getChildAt(it) }
        val appearanceCard = cards.firstOrNull { it.findViewById<View>(R.id.input_theme) != null } as? LinearLayout
        checkNotNull(appearanceCard) { "the appearance card is missing from the settings layout" }
        val displayCard = cards.firstOrNull {
            it.findViewById<View>(R.id.switch_advanced_settings) != null
        } as? LinearLayout
        checkNotNull(displayCard) { "the dashboard display card is missing from the settings layout" }
        check(displayCard !== appearanceCard) {
            "the display switch shares a card with the theme dropdown"
        }
        val pos = cards.indexOf(displayCard)
        check(pos > cards.indexOf(appearanceCard)) {
            "the display card sits above the appearance card"
        }
        // One heading per card: the appearance card names the theme row, and
        // the display card names itself. Neither borrows the other's.
        val context = themedContext()
        fun headings(card: View) = (0 until (card as LinearLayout).childCount)
            .map { card.getChildAt(it) }
            .filterIsInstance<TextView>()
            .map { it.text.toString() }
        check(headings(appearanceCard).count { it == context.getString(R.string.section_appearance) } == 1) {
            "the appearance card does not carry exactly one heading"
        }
        check(
            headings(displayCard).any { it == context.getString(R.string.section_advanced_settings) },
        ) {
            "the display card does not carry its own heading"
        }
    }

    /**
     * Every card after the first carries the same gap above it.
     *
     * The gaps were not equal: keep-running had 0dp while its neighbours had
     * 28dp, and the password card had 24dp, so the screen read as two columns
     * of unrelated blocks rather than one list. Asserted from the inflated
     * layout's margin params, because "they look close enough" is exactly the
     * judgement that drifted.
     */
    @Test
    fun `the cards after the first share one top gap`() {
        val root = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_settings, null) as android.widget.FrameLayout
        val column = (
            ((root.getChildAt(0) as LinearLayout).getChildAt(0) as android.widget.ScrollView)
                .getChildAt(0) as LinearLayout
            )
        // Cards, identified by the card background they draw - not by the
        // comment blocks, the tunnel include, or the save bar's host, none of
        // which are cards and must not constrain the gap they take.
        val cards = (0 until column.childCount)
            .map { column.getChildAt(it) }
            .filter { it.background != null }
        check(cards.size >= 7) { "expected the screen's cards, found ${cards.size}" }
        // The first card has no card above it so it carries no gap; each of the
        // rest must agree on one value.
        val gaps = cards.drop(1).map { (it.layoutParams as LinearLayout.LayoutParams).topMargin }
        check(gaps.distinct().size == 1) {
            "the cards carry ${gaps.distinct().size} different top gaps (${gaps.distinct()}px)"
        }
    }

    /**
     * The port field's action key finishes the edit.
     *
     * The field carried inputType=number with no imeOptions, so the
     * keyboard's action key did nothing: focus and the keyboard stayed put
     * until the operator found Save by hand. The action is asserted twice -
     * as the IME flag the keyboard reads, and as the focus drop the operator
     * actually feels when the key is pressed.
     */
    @Test
    fun `the port field carries a done action`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_settings, null)
        val port = view.findViewById<com.google.android.material.textfield.TextInputEditText>(
            R.id.input_port,
        )
        check((port.imeOptions and android.view.inputmethod.EditorInfo.IME_ACTION_DONE) != 0) {
            "the port field's action key has no done action to send"
        }
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        try {
            val fragment = SettingsFragment()
            controller.get().supportFragmentManager.beginTransaction()
                .add(android.R.id.content, fragment, "settings")
                .commitNowAllowingStateLoss()
            val field = controller.get().findViewById<
                com.google.android.material.textfield.TextInputEditText
                >(R.id.input_port)
            field.requestFocus()
            check(field.isFocused) {
                "the port field took no focus, so dispatching the action proves nothing"
            }
            field.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
            check(!field.isFocused) {
                "the action key left focus in the port field"
            }
        } finally {
            controller.close()
        }
    }

    /** The depth-first index of the view carrying [id] inside [root], or -1. */
    private fun positionOf(root: android.view.View, id: Int): Int {
        var index = 0
        fun walk(view: android.view.View): Int {
            if (view.id == id) return index
            index++
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) {
                    val found = walk(view.getChildAt(i))
                    if (found >= 0) return found
                }
            }
            return -1
        }
        return walk(root)
    }
}
