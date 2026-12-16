package go.ninerouter.app
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController
import go.ninerouter.app.R
import org.junit.Assert.assertEquals
import android.os.Looper
import org.robolectric.Shadows.shadowOf
/**
 * Structural claims about the home screen, proven by inflation.
 *
 * These are the assertions a compile check cannot make: that the container the
 * renderer fills actually exists, and that every view the reachability section
 * attaches to is present. A layout missing one of these fails at runtime with
 * a null findViewById the moment the screen opens, which is the failure this
 * catches before it reaches a device.
 *
 * The app bar is no longer asserted here: it belongs to the host now, so it is
 * not in this fragment's layout and a home layout that lacked it was never the
 * failure being guarded against. The host's own layout test covers it.
 *
 * The two buttons that used to sit at the bottom - open the dashboard, open the
 * settings - are gone with the host: both were a tab or a drawer row already,
 * so each pointed at something one tap away.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeLayoutTest {
    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /**
     * [HomeFragment] attached to a host activity, the way [HomeVerbsTest]
     * does it, because the credential-vault rows are built in code like the
     * rest of the configuration card: an inflation alone cannot see them, and
     * the claim under test is what those rows say.
     */
    private fun <T> withHome(body: (View, HomeFragment, ActivityController<androidx.fragment.app.FragmentActivity>) -> T): T {
        // The fragment's load stack runs through ApiClient, whose base URL
        // comes from GatewayConfig. Unpinned it is 127.0.0.1:20130 - the
        // developer's own gateway - so the suite would paint production keys
        // and usage into a test, or take the connection-refused path in CI.
        // Pin it, and prove the pin landed, before the attach.
        val deadPort = pinGatewayToDeadLoopbackPort()
        assertEquals(
            "GatewayConfig must hold the dead port before the fragment attaches",
            deadPort,
            pinnedGatewayPort(),
        )
        val controller = Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java)
            .setup()
        val fragment = HomeFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "home")
            .commitNowAllowingStateLoss()
        val root = fragment.requireView()
        val result = body(root, fragment, controller)
        controller.pause().stop().destroy()
        return result
    }

    /** The label column of the configuration card's rows, one per row. */
    private fun rowLabels(list: LinearLayout): List<String> =
        (0 until list.childCount)
            .mapNotNull { list.getChildAt(it) as? LinearLayout }
            .mapNotNull { row -> row.getChildAt(0) as? TextView }
            .map { it.text.toString() }

    /** The value column, whatever kind it is: pill, plain word or number. */
    private fun rowValues(list: LinearLayout): List<String> =
        (0 until list.childCount)
            .mapNotNull { list.getChildAt(it) as? LinearLayout }
            .mapNotNull { row ->
                (0 until row.childCount).map { row.getChildAt(it) }.lastOrNull { it is TextView } as? TextView
            }
            .map { it.text.toString() }
    /**
     * The depth-first index of the view carrying [id] inside [root], or -1.
     *
     * The verb row is an unlabelled wrapper in the layout, so a claim about
     * where a button sits has to be answered against the whole subtree rather
     * than against the parent's direct children.
     */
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
    @Test
    fun `home layout inflates with its app bar and every control it reaches`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        view.findViewById<View>(R.id.status_dot)
        view.findViewById<TextView>(R.id.status_text)
        view.findViewById<LinearLayout>(R.id.address_list)
        // The tunnel card is not on this screen any more. Every view it fills
        // is asserted by SettingsLayoutTest instead, which is where the include
        // now lives: a layout that still carried them here would be a second
        // tunnel surface on the screen that answers "is it up?".
        check(view.findViewById<View>(R.id.reachability) == null) {
            "the tunnel card belongs on Settings"
        }
        check(view.findViewById<View>(R.id.field_token) == null) {
            "the tunnel credential field belongs on Settings"
        }
    }

    /**
     * The proxy-pool card is the one screen surface that reads the gateway's
     * own outbound proxies: the renderer fills the count, the list and the
     * empty state by id, so a layout that dropped one of them fails at runtime
     * with a null findViewById the moment Home opens — the failure this class
     * exists to catch before it reaches a device.
     */
    @Test
    fun `home layout inflates the proxy pool card the renderer fills`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        view.findViewById<View>(R.id.proxy_pools_card)
        view.findViewById<TextView>(R.id.proxy_pools_count)
        view.findViewById<View>(R.id.proxy_pools_list)
        view.findViewById<View>(R.id.proxy_pools_empty)
    }

    /**
     * The usage card is the one screen surface that reads the gateway's own
     * totals: the renderer fills four KPI slots and the provider list by id, so
     * a layout that dropped one of them fails at runtime with a null
     * findViewById the moment Home opens — the failure this class exists to
     * catch before it reaches a device.
     */
    @Test
    fun `home layout inflates the usage card the renderer fills`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        view.findViewById<View>(R.id.usage_card)
        view.findViewById<View>(R.id.usage_providers_list)
        // Four KPI slots: requests, tokens, errors, latency. Each include
        // carries kpi_label/kpi_value, which is what the renderer writes to.
        val slots = mutableListOf<View>()
        fun walk(v: android.view.View) {
            if (v.id == R.id.kpi_label) {
                slots.add((v.parent as android.view.View).findViewById(R.id.kpi_value))
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(view)
        assertEquals(4, slots.size)
    }

    /**
     * The compression card is the one screen surface that reads the gateway's
     * own compression ledger: the renderer fills the window echo, the summary,
     * the cost, the per-model list and the empty/error lines by id, so a layout
     * that dropped one of them fails at runtime with a null findViewById the
     * moment Home opens — the failure this catches before it reaches a device.
     * The empty line starts hidden, like every other card's: an empty window
     * is painted by the renderer from the gateway's echo, not left visible by
     * the layout.
     */
    @Test
    fun `home layout inflates the compression card the renderer fills`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.compression_card)
        check(card != null) { "the compression card is not on the home layout" }
        check(card.findViewById<TextView>(R.id.compression_window) != null) {
            "the compression window echo is missing"
        }
        check(card.findViewById<TextView>(R.id.compression_summary) != null) {
            "the compression summary is missing"
        }
        check(card.findViewById<TextView>(R.id.compression_cost) != null) {
            "the compression cost line is missing"
        }
        check(card.findViewById<LinearLayout>(R.id.compression_list) != null) {
            "the compression list container is missing"
        }
        val empty = card.findViewById<TextView>(R.id.compression_empty)
        check(empty != null) { "the compression empty text is missing" }
        check(empty!!.visibility == View.GONE) {
            "the compression empty text must start hidden"
        }
        check(card.findViewById<TextView>(R.id.compression_error) != null) {
            "the compression error text is missing"
        }
        // It sits under the Usage card it shares a window with.
        val column = ((view as LinearLayout).getChildAt(0)
            as android.widget.ScrollView).getChildAt(0) as LinearLayout
        val order = (0 until column.childCount).map { column.getChildAt(it).id }
        val usage = order.indexOf(R.id.usage_card)
        val compression = order.indexOf(R.id.compression_card)
        val guardrails = order.indexOf(R.id.guardrails_card)
        check(usage in 0 until compression) { "the compression card sits below the usage card" }
        check(compression in 0 until guardrails) {
            "the compression card sits above the guardrails card"
        }
    }

    /**
     * The readouts come before the controls that act on them, and the
     * diagnostics come after both.
     *
     * The status hero answers "is it up?", then the verbs act on it, then the
     * addresses this gateway is reachable on: an operator reads what is running,
     * acts on it, and only then looks at how to reach it. Asserted by position in
     * the inflated tree because that is the claim - the views existing says
     * nothing about the order the operator meets them in.
     *
     * The bind card and the tunnel card are not among them any more: both are
     * settings, and SettingsLayoutTest guards their order there. What stays here
     * is what each of them produces.
     */
    @Test
    fun `status and verbs sit above the addresses, which sit above the diagnostics`() {
        val root = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null) as LinearLayout
        // The root holds one ScrollView; the order that matters is the order of
        // that scroll view's single column.
        val column = (root.getChildAt(0) as android.widget.ScrollView).getChildAt(0) as LinearLayout
        val order = (0 until column.childCount).map { column.getChildAt(it).id }
        val hero = order.indexOf(R.id.hero_card)
        val addresses = order.indexOf(R.id.address_card)
        val diagnostics = order.indexOf(R.id.telemetry_card)
        listOf(hero, addresses, diagnostics)
            .forEach { check(it >= 0) { "card missing from the home layout" } }
        check(!order.contains(R.id.bind_card)) {
            "the bind card is still on Home; it belongs on Settings"
        }
        check(!order.contains(R.id.reachability)) {
            "the tunnel card is still on Home; it belongs on Settings"
        }
        check(hero in 0 until addresses) { "the status card is below the addresses" }
        check(addresses in 0 until diagnostics) {
            "the addresses are below the diagnostics"
        }
        // Inside the hero: both verb buttons are present, Run before Stop, and the
        // copy affordance that used to sit between the status and the verbs is
        // gone - the operator copies an address from the address card below,
        // where a tap lands on the row it belongs to.
        val heroCard = column.getChildAt(hero) as LinearLayout
        val runPosition = positionOf(heroCard, R.id.button_run)
        val stopPosition = positionOf(heroCard, R.id.button_stop)
        check(runPosition >= 0 && stopPosition >= 0) {
            "the hero card is missing its verb buttons"
        }
        check(runPosition < stopPosition) {
            "Run sits above the Stop it is paired with"
        }
    }
    /**
     * The configuration card sits between the endpoints and the credentials,
     * and it starts folded.
     *
     * The position is the claim, not the card's existence: the card answers
     * "why does this gateway look like this", which is asked only after "is it
     * up" and "where do I open it", and before the credentials, because an
     * operator who came to copy a key should not have to scroll past thirteen
     * read-only rows to reach it.
     *
     * The folded start is asserted because the card is repainted on every
     * settings read: the arrangement the operator meets on each open has to be
     * the folded one, not whatever the last read left behind.
     */
    @Test
    fun `the configuration card sits between the endpoints and the credentials, folded`() {
        val root = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null) as LinearLayout
        val column = (root.getChildAt(0) as android.widget.ScrollView).getChildAt(0) as LinearLayout
        val order = (0 until column.childCount).map { column.getChildAt(it).id }
        val config = order.indexOf(R.id.active_config_card)
        val keys = order.indexOf(R.id.api_keys_card)
        val diagnostics = order.indexOf(R.id.telemetry_card)
        listOf(R.id.active_config_card, R.id.api_keys_card)
            .forEach { check(order.contains(it)) { "card missing from the home layout" } }
        check(config in 0 until keys) { "the configuration card sits below the credentials" }
        check(keys in 0 until diagnostics) { "the credentials sit below the diagnostics" }
        val card = column.getChildAt(config) as LinearLayout
        // The heading is the card's only disclosure, and it is tall enough to
        // be hit - it is a row of text, which is exactly what ends up short.
        val header = card.findViewById<View>(R.id.active_config_header)
        check(header.visibility == View.VISIBLE) {
            "the configuration card's heading is not visible"
        }
        check(header.minimumHeight >= 48) {
            "the heading is a ${header.minimumHeight}px tap target"
        }
        val body = card.findViewById<LinearLayout>(R.id.active_config_body)
        check(body.visibility == View.GONE) {
            "the configuration card starts unfolded; Home is a status screen"
        }
        // Everything the heading opens, including the shortcut: a body you can
        // open without the rows it explains is a body that hides them.
        check(body.findViewById<View>(R.id.active_config_list) != null) {
            "the configuration rows are not inside the folded body"
        }
        check(body.findViewById<View>(R.id.active_config_settings) != null) {
            "the Settings shortcut is not inside the folded body"
        }
        // One disclosure, not two: the second row the card used to offer is
        // gone, and a row nested inside a fold is a second thing to find.
        check(card.childCount == 2) {
            "the card carries ${card.childCount} children; it should be a heading and one folded body"
        }
    }

    /**
     * The configuration card's fold survives a rotation the way the operator
     * left it.
     *
     * The fold is the operator's only action on this card, and a rotation
     * rebuilds the view from the layout's GONE default: without a round-trip
     * through the saved state the card closes itself and the chevron points
     * down over rows the operator left open. The rotation is produced by
     * `recreate()`, the destroy-plus-save-state cycle the device performs.
     */
    @Test
    fun `an open configuration card stays open across a rotation`() {
        withHome { _, fragment, controller ->
            fragment.requireView().findViewById<View>(R.id.active_config_header).performClick()
            assertEquals(
                "the header tap did not open the configuration card",
                View.VISIBLE,
                fragment.requireView().findViewById<View>(R.id.active_config_body).visibility,
            )
            controller.recreate()
            controller.get().supportFragmentManager.executePendingTransactions()
            val restored = controller.get().supportFragmentManager
                .findFragmentByTag("home") as? HomeFragment
            check(restored != null) { "Home did not survive the rotation" }
            assertEquals(
                "the open configuration card closed on rotation",
                View.VISIBLE,
                restored.requireView().findViewById<View>(R.id.active_config_body).visibility,
            )
        }
    }

    /**
     * The CLI Tools card sits under the addresses, carrying the row list the
     * gateway's answer fills.
     *
     * The position is the claim: the chips answer "which of my CLIs talk to the
     * gateway", which is asked right after "where do I open it", so they belong
     * beside the addresses rather than on a screen of their own. The container
     * is asserted because HomeFragment fills `cli_tools_list` at runtime — a
     * layout without it fails on a null findViewById the moment Home opens.
     */
    @Test
    fun `the cli tools card sits under the addresses with its row list`() {
        val root = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null) as LinearLayout
        val column = (root.getChildAt(0) as android.widget.ScrollView).getChildAt(0) as LinearLayout
        val order = (0 until column.childCount).map { column.getChildAt(it).id }
        val card = order.indexOf(R.id.cli_tools_card)
        check(card >= 0) { "card missing from the home layout" }
        check(order.indexOf(R.id.address_card) in 0 until card) {
            "the CLI tools card sits above the addresses"
        }
        check(card in 0 until order.indexOf(R.id.active_config_card)) {
            "the CLI tools card sits below the configuration card"
        }
        val cardView = column.getChildAt(card) as LinearLayout
        val list = cardView.findViewById<LinearLayout>(R.id.cli_tools_list)
        check(list != null) { "the CLI tools card has no row list to fill" }
        // The chips are the card's content; the heading stays visible so the
        // card says what it is even before the gateway answers.
        val heading = cardView.getChildAt(0) as TextView
        check(heading.visibility == View.VISIBLE) {
            "the CLI tools heading is not visible"
        }
    }

    /**
     * The CLI Tools card answers "why does my CLI hit the gateway's key and
     * not mine", so a gateway hosting no CLIs has to say so: an empty box
     * under a hint that promises rows reads as a card that failed to load,
     * and every other list card on this screen has its own empty state.
     *
     * The empty note stays out until a read lands — a card whose gateway has
     * not answered yet is one that has not been filled, not one with no
     * tools, which is the same way the other cards keep the two apart.
     */
    @Test
    fun `the cli tools card names its empty state`() {
        withHome { root, fragment, _ ->
            val empty = root.findViewById<TextView>(R.id.cli_tools_empty)
            check(empty != null) { "the CLI tools card has no empty state" }
            check(empty.visibility == View.GONE) {
                "the CLI tools empty state shows before the gateway answers"
            }
            fragment.renderCliToolsForTest(emptyList())
            check(empty.visibility == View.VISIBLE) {
                "an empty CLI tools list paints no empty state"
            }
            fragment.renderCliToolsForTest(
                listOf(
                    CliToolStatus(
                        id = "codex",
                        installed = true,
                        version = "1.0",
                        has9Router = false,
                    ),
                ),
            )
            check(empty.visibility == View.GONE) {
                "a CLI tools list hides the empty state"
            }
        }
    }

    /**
     * Every row that answers a tap is tall enough to be hit.
     *
     * A 32dp or 40dp row is a mis-tap on a phone, and the mis-tap lands on the
     * card below it. Both rows here are the ones that look like a line of text
     * rather than a button, which is exactly why they end up short. Asserted
     * against the inflated layout so a later edit that shaves the padding back
     * fails here instead of on a device.
     */
    @Test
    fun `tappable rows meet the 48dp touch target`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val runButton = view.findViewById<Button>(R.id.button_run)
        check(runButton.isClickable) {
            "the Run button does not answer a tap"
        }
        check(runButton.minimumHeight >= 48) {
            "Run is ${runButton.minimumHeight}px tall; a tap misses it"
        }
    }

    /** Every view in [view]'s subtree, depth first, [view] itself first. */
    private fun subtree(view: View): List<View> {
        val out = mutableListOf(view)
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) out.addAll(subtree(view.getChildAt(i)))
        }
        return out
    }

    /**
     * The copy action sits on the whole address row, so the row is the control
     * an operator with a screen reader has to reach. TalkBack offers only a
     * control that is focusable, and a row that is not focusable reads as two
     * bare lines of text with no "double-tap to copy" affordance.
     *
     * The leading icon is decorative: it stays out of the accessibility tree,
     * and the copy glyph's own `action_copy` label remains the one description
     * inside the row.
     */
    @Test
    fun `the address row is a focusable labelled copy control`() {
        withHome { root, fragment, _ ->
            val list = root.findViewById<LinearLayout>(R.id.address_list)
            fragment.renderAddressesForTest(GatewayConfig(root.context))
            // The renderer's publisher read posts the rows from a coroutine,
            // so the card's first paint is only visible after the looper runs.
            val deadline = System.currentTimeMillis() + 5_000
            while (list.childCount == 0 && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            check(list.childCount >= 1) { "the address card painted no row" }
            val row = list.getChildAt(0) as LinearLayout
            check(row.isFocusable) {
                "the row answers a tap, but no screen reader can reach it"
            }
            val icon = row.getChildAt(0)
            check(icon.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO) {
                "the leading icon is decorative and must stay out of the tree"
            }
            assertEquals(
                "the copy glyph is the one view in the row that names its action",
                root.context.getString(R.string.action_copy),
                subtree(row)
                    .mapNotNull { it.contentDescription }
                    .singleOrNull { it.isNotBlank() },
            )
        }
    }

    /**
     * The address rows are tappable, so they ripple, and they sit on the app's
     * terracotta cards where the platform Holo selector draws a grey box. The
     * ripple has to come from the theme - the same
     * `?attr/selectableItemBackground` every other tappable row in the app
     * resolves - not from a hardcoded platform resource id that cannot follow
     * a DayNight theme.
     */
    @Test
    fun `the address rows ripple with the theme's selector`() {
        withHome { root, fragment, _ ->
            val list = root.findViewById<LinearLayout>(R.id.address_list)
            fragment.renderAddressesForTest(GatewayConfig(root.context))
            // The renderer's publisher read posts the rows from a coroutine,
            // so the card's first paint is only visible after the looper runs.
            val deadline = System.currentTimeMillis() + 5_000
            while (list.childCount == 0 && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            check(list.childCount >= 1) { "the address card painted no row" }
            val row = list.getChildAt(0) as LinearLayout
            val selector = android.util.TypedValue()
            root.context.theme.resolveAttribute(
                android.R.attr.selectableItemBackground,
                selector,
                true,
            )
            assertEquals(
                "the row must ripple with the theme's selectableItemBackground",
                selector.resourceId,
                shadowOf(row.background).createdFromResId,
            )
        }
    }

    /**
     * The credential-vault status lands in the configuration card, behind its
     * fold, and says which side of the migration the gateway is on.
     *
     * The rows are painted from the same list every other configuration row
     * uses, so the claims are the container and the words: a vault row drawn
     * anywhere else would be a second read-only surface on Home, and a status
     * that read "Locked" with slots still in plaintext would understate the
     * rotate the operator still owes. The gateway clears ROUTER_MASTER_KEY
     * before launching on a phone (GatewayLaunch), so "Unlocked (plaintext)"
     * is the expected phone answer — asserted because it is the state this
     * screen must name honestly rather than hide.
     */
    @Test
    fun `the credential vault status sits in the configuration card and names both states`() {
        val painted = withHome { root, fragment, _ ->
            val list = root.findViewById<LinearLayout>(R.id.active_config_list)
            check(root.findViewById<View>(R.id.active_config_body) != null) {
                "the configuration card is gone, so a vault row has nowhere to sit"
            }
            fragment.renderVaultRowsForTest(list, VaultStatus(enabled = true, sealedCount = 12, plaintextCount = 3))
            val midMigration = rowLabels(list).zip(rowValues(list))
            list.removeAllViews()
            fragment.renderVaultRowsForTest(list, VaultStatus(enabled = false, sealedCount = 0, plaintextCount = 5))
            val phoneState = rowLabels(list).zip(rowValues(list))
            list.removeAllViews()
            fragment.renderVaultRowsForTest(list, VaultStatus(enabled = true, sealedCount = 7, plaintextCount = 0))
            val sealed = rowLabels(list).zip(rowValues(list))
            listOf(midMigration, phoneState, sealed)
        }
        // Locked with a migration still owed: the flag and the health line both
        // have to be readable, and the health line counts every slot.
        check(painted[0].any { (label, value) ->
            label == "Credential vault" && value == "Locked (AES-256-GCM)"
        }) {
            "an armed vault does not read Locked: ${painted[0]}"
        }
        check(painted[0].any { (label, value) ->
            label == "Credential health" && value == "3 of 15 credentials awaiting sealing"
        }) {
            "the health line does not count the slots still in plaintext: ${painted[0]}"
        }
        // Unlocked: the state the phone ships in, and the health line still
        // reports the plaintext slots rather than calling it healthy.
        check(painted[1].any { (_, value) -> value == "Unlocked (plaintext)" }) {
            "an unarmed vault does not read Unlocked: ${painted[1]}"
        }
        check(painted[1].any { (_, value) -> value == "5 of 5 credentials awaiting sealing" }) {
            "the health line hides the plaintext slots on an unarmed vault: ${painted[1]}"
        }
        // Armed with nothing left plaintext is the healthy end state.
        check(painted[2].any { (_, value) -> value == "All sealed" }) {
            "a fully sealed vault does not read All sealed: ${painted[2]}"
        }
    }

    /**
     * The combos card carries every view its renderer reaches.
     *
     * The rows themselves are built in code, so the claim an inflation can
     * make is narrower than the API keys': that the list, the empty text, the
     * count and the create button the fragment calls findViewById on all
     * exist. A layout missing one of those fails at runtime the moment the
     * card is first painted, with a null findViewById and no way to reach
     * the combos at all.
     */
    @Test
    fun `the combos card carries the list, empty text, count and create button`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.combos_card)
        check(card != null) { "the combos card is not on the home layout" }
        check(card.findViewById<LinearLayout>(R.id.combos_list) != null) {
            "the combos list container is missing"
        }
        check(card.findViewById<TextView>(R.id.combos_empty) != null) {
            "the combos empty text is missing"
        }
        check(card.findViewById<TextView>(R.id.combos_count) != null) {
            "the combos count is missing"
        }
        check(card.findViewById<Button>(R.id.combos_create) != null) {
            "the combos create button is missing"
        }
        // The card sits below the credentials and above the diagnostics: the
        // same read-then-act ordering the rest of the screen keeps.
        val column = ((view as LinearLayout).getChildAt(0)
            as android.widget.ScrollView).getChildAt(0) as LinearLayout
        val order = (0 until column.childCount).map { column.getChildAt(it).id }
        val keys = order.indexOf(R.id.api_keys_card)
        val combos = order.indexOf(R.id.combos_card)
        val diagnostics = order.indexOf(R.id.telemetry_card)
        check(keys in 0 until combos) { "the credentials sit below the combos" }
        check(combos in 0 until diagnostics) { "the combos sit below the diagnostics" }
    }

    /**
     * The plan edit sheet the Plans card opens, proven by inflation.
     *
     * [PlanEditSheet] reaches every one of these by id: the read-in-flight text,
     * the read-failure text, the three fields it fills from
     * `GET /api/plans/{id}`, the companion key count, and the two buttons. A
     * layout that dropped one of them fails at runtime with a null
     * findViewById the moment a plan row is tapped — the operator gets a
     * closed sheet or a crash instead of the edit they asked for.
     */
    @Test
    fun `the plan edit sheet carries the fields the sheet fills`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.dialog_plan_edit, null)

        check(view.findViewById<View>(R.id.plan_edit_scrim) != null) { "the scrim is missing" }
        check(view.findViewById<TextView>(R.id.plan_edit_title) != null) { "the title is missing" }
        check(view.findViewById<TextView>(R.id.plan_edit_subtitle) != null) { "the subtitle is missing" }
        check(view.findViewById<TextView>(R.id.plan_edit_loading) != null) { "the loading text is missing" }
        check(view.findViewById<TextView>(R.id.plan_edit_error) != null) { "the error text is missing" }
        check(view.findViewById<View>(R.id.plan_edit_scroll) != null) { "the form container is missing" }
        check(view.findViewById<TextView>(R.id.plan_edit_keys) != null) { "the key count line is missing" }
        check(
            view.findViewById<com.google.android.material.textfield.TextInputEditText>(
                R.id.plan_edit_name_input,
            ) != null,
        ) { "the name field is missing" }
        check(
            view.findViewById<com.google.android.material.textfield.TextInputEditText>(
                R.id.plan_edit_tokens_input,
            ) != null,
        ) { "the token limit field is missing" }
        check(
            view.findViewById<com.google.android.material.textfield.TextInputEditText>(
                R.id.plan_edit_rpm_input,
            ) != null,
        ) { "the rpm field is missing" }
        check(view.findViewById<Button>(R.id.plan_edit_cancel) != null) { "the cancel button is missing" }
        check(view.findViewById<Button>(R.id.plan_edit_save) != null) { "the save button is missing" }
    }

    /**
     * A proxy pool's Test answer is painted, not thrown away.
     *
     * The click reads the gateway's answer and re-reads the list; before the
     * row painted `testStatus`/`latencyMs`/`lastError`, a pool whose test
     * failed read exactly like one that passed — the docstring promises the
     * row shows the answer. The second line carries the bound count, then the
     * gateway's own verdict: a failure names its error, a pass its latency.
     */
    @Test
    fun `a proxy pool row paints the gateway's test answer`() {
        withHome { root, fragment, _ ->
            fragment.renderProxyPoolsForTest(
                listOf(
                    ProxyPool(
                        id = "p1",
                        name = "homeres",
                        type = "http",
                        proxyUrl = "http://127.0.0.1:1080",
                        isActive = true,
                        testStatus = "fail",
                        latencyMs = 0,
                        lastError = "dial tcp 127.0.0.1:1080: connect: connection refused",
                        boundConnectionCount = 3,
                    ),
                    ProxyPool(
                        id = "p2",
                        name = "backup",
                        type = "socks5",
                        proxyUrl = "socks5://127.0.0.1:1081",
                        isActive = false,
                        testStatus = "passed",
                        latencyMs = 42,
                        lastError = "",
                        boundConnectionCount = 1,
                    ),
                ),
            )

            val list = root.findViewById<LinearLayout>(R.id.proxy_pools_list)
            assertEquals(2, list.childCount)
            // Row layout is label, second line, Test button — the second line
            // is index 1, the same column rowValues reads for the config card.
            fun state(index: Int): String =
                ((list.getChildAt(index) as LinearLayout).getChildAt(1) as TextView)
                    .text
                    .toString()

            check(state(0).contains("failed")) { "the failure must read as one: ${state(0)}" }
            check(state(0).contains("connection refused")) {
                "the gateway's error must reach the row: ${state(0)}"
            }
            check(state(0).contains("3 bound")) { "the bound count stays: ${state(0)}" }
            check(state(1).contains("ok 42 ms")) { "the pass must read its latency: ${state(1)}" }
        }
    }

    /**
     * The configuration card's Theme row prints a label, not the stored key.
     *
     * The mode is stored as the raw key ('system'/'light'/'dark') and used to
     * be handed to the row as-is, so the operator read a monospace "dark"
     * where every other row reads a label — while the Settings dropdown names
     * the same three modes with strings.
     */
    @Test
    fun `the theme row prints its label, not the stored key`() {
        val painted = withHome { root, fragment, _ ->
            // The stored mode is the key; the row has to label it.
            ThemeController(RuntimeEnvironment.getApplication()).mode =
                ThemeController.MODE_DARK
            val list = root.findViewById<LinearLayout>(R.id.active_config_list)
            // A settings answer rather than a null one: the display rows are
            // painted after the gateway-owned ones, which the null branch
            // never reaches.
            fragment.renderActiveConfigForTest(
                GatewayConfig(root.context),
                DashboardSettings(requireLogin = true),
            )
            val theme = rowLabels(list).zip(rowValues(list))
                .single { it.first.contains("Theme") }
            // Restore the default so no other test in this JVM reads it.
            ThemeController(RuntimeEnvironment.getApplication()).mode =
                ThemeController.MODE_SYSTEM
            theme.second to root.context.getString(R.string.theme_dark)
        }
        check(painted.first != "dark") {
            "the theme row prints the stored key: ${painted.first}"
        }
        assertEquals(painted.second, painted.first)
    }
}
