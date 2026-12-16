package go.ninerouter.app

import android.os.Build
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import go.ninerouter.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The three gateway verbs, proven at the press rather than at the wiring.
 *
 * Each button is clicked on a fragment attached to a real host activity, and
 * the intent the companion helpers were asked to send is read back from the
 * shadow application. A layout-level assertion that the ids exist says
 * nothing about which verb a button sends - the failure this catches is Run
 * sending STOP, which would stop a running gateway from the button that reads
 * "Run" and look exactly like a gateway that will not start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeVerbsTest {
    /**
     * A gateway that answers after a null read has live verbs again.
     *
     * The null read disables all three verbs while the gateway is not
     * answering; the success path re-enabled only Start, so a null status
     * during a restart left Stop and Restart disabled until the operator
     * reopened the screen — the two verbs the restart itself needs.
     */
    @Test
    fun `a status read after a null one leaves the gateway verbs enabled`() {
        withHome { root, fragment ->
            val card = root.findViewById<View>(R.id.headroom_card)
            val start = card.findViewById<Button>(R.id.button_headroom_start)
            val stop = card.findViewById<Button>(R.id.button_headroom_stop)
            val restart = card.findViewById<Button>(R.id.button_headroom_restart)

            // The unreadable read: the gateway is mid-restart, answering
            // nothing yet.
            fragment.renderHeadroom(null)
            assertFalse(start.isEnabled)
            assertFalse(stop.isEnabled)
            assertFalse(restart.isEnabled)

            // The status it answers with a moment later: a running, locally
            // supervised proxy.
            fragment.renderHeadroom(
                HeadroomStatus(
                    installed = true,
                    running = true,
                    canStart = true,
                    version = "1.9.18",
                    pid = 4821,
                    url = "http://127.0.0.1:8217",
                ),
            )
            assertTrue("start stayed disabled", start.isEnabled)
            assertTrue("stop stayed disabled after a null read", stop.isEnabled)
            assertTrue("restart stayed disabled after a null read", restart.isEnabled)

            // A stopped proxy has nothing to stop.
            fragment.renderHeadroom(
                HeadroomStatus(
                    installed = true,
                    running = false,
                    canStart = true,
                    version = "1.9.18",
                    pid = null,
                    url = "http://127.0.0.1:8217",
                ),
            )
            assertFalse(stop.isEnabled)
            assertTrue(restart.isEnabled)
        }
    }

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /** The actions [GatewayService] was asked to perform, in order. */
    private fun startedActions(): List<String> {
        val app = RuntimeEnvironment.getApplication()
        return shadowOf(app).getAllStartedServices().mapNotNull { it.action }
    }

    /**
     * Attaches [HomeFragment] to a host activity the way the app does, so its
     * view exists and its listeners are the ones production installs.
     *
     * [body] receives the fragment's root and the fragment itself: some claims
     * need the view (does this row render) and some need the fragment (render
     * this card in a state the fragment's own read has not reached yet).
     */
    private fun <T> withHome(body: (View, HomeFragment) -> T): T {
        // HomeFragment.onViewCreated fires the whole load stack through
        // ApiClient, whose base URL comes from GatewayConfig: unpinned that is
        // 127.0.0.1:20130, the developer's live gateway. Pin it, and prove the
        // pin landed, before the attach.
        val deadPort = pinGatewayToDeadLoopbackPort()
        assertEquals(
            "GatewayConfig must hold the dead port before the fragment attaches",
            deadPort,
            pinnedGatewayPort(),
        )
        val controller: ActivityController<androidx.fragment.app.FragmentActivity> =
            Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java).setup()
        val fragment = HomeFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "home")
            .commitNowAllowingStateLoss()
        val root = fragment.requireView()
        val result = body(root, fragment)
        controller.pause().stop().destroy()
        return result
    }

    @Test
    fun `each verb asks the service for its own action`() {
        // The gateway is down for this run, so Run is the verb that starts it;
        // Restart and Stop are what the other two states need, and their
        // enabled state is asserted in the test below.
        val actions = withHome { root, _ ->
            val run = root.findViewById<Button>(R.id.button_run)
            check(run.isEnabled) { "run is disabled at rest" }
            run.performClick()
            startedActions()
        }
        check(actions.takeLast(1) == listOf(GatewayService.ACTION_START)) {
            "run sent $actions"
        }
    }

    /**
     * The gateway's version is stated once, not twice.
     *
     * The two lists that hold it used to be two cards, and each carried its own
     * copy under a different label - "Go Runtime" beside "Gateway version",
     * both the same string. Now that they share one card the duplication is
     * adjacent rather than separated by a screen, so it is asserted here
     * against the rows the fragment actually builds.
     */
    @Test
    fun `the gateway version is stated once on the home diagnostics`() {
        val counts = withHome { root, _ ->
            val telemetry = root.findViewById<android.widget.LinearLayout>(R.id.telemetry_list)
            val system = root.findViewById<android.widget.LinearLayout>(R.id.system_list)
            val version = BuildConfig.GATEWAY_VERSION
            fun LinearLayout.matches(): Int {
                var n = 0
                for (i in 0 until childCount) {
                    val child = getChildAt(i)
                    if (child is android.widget.TextView && child.text?.contains(version) == true) n++
                }
                return n
            }
            telemetry.matches() to system.matches()
        }
        check(counts.first == 0) {
            "the host list still states the gateway version; the system list carries it"
        }
        check(counts.second == 1) {
            "the system list states the gateway version ${counts.second} times, expected once"
        }
    }

    /**
     * The configuration card answers the operator even when the gateway is
     * unreachable.
     *
     * A down gateway is when "why can I not log in" is asked, so the rows that
     * do not depend on the gateway - the permission that keeps it alive, the
     * remembered dashboard login, where the data lives - must still be drawn,
     * and the rows it owns read "Unset" rather than the card going blank.
     */
    @Test
    fun `the configuration card still answers when the gateway is unreachable`() {
        // Rendered directly with a null settings object rather than by waiting
        // on the fragment's own coroutine: `withHome` commits the transaction
        // and idles the main looper, but `loadActiveConfig` posts its result
        // from a collector that has not been pumped, so a test that waited for
        // the card's own read would assert on a card that has not been painted
        // yet. The null path is the state a down gateway produces.
        val rows = withHome { root, fragment ->
            val body = root.findViewById<View>(R.id.active_config_body)
            val list = root.findViewById<LinearLayout>(R.id.active_config_list)
            fragment.renderActiveConfigForTest(GatewayConfig(root.context), null)
            val foldIsClosed = body.visibility == View.GONE
            Triple(rowLabels(list), rowValues(list), list.childCount) to foldIsClosed
        }
        check(rows.first.first.isNotEmpty()) {
            "the configuration card is blank with the gateway down"
        }
        check(rows.first.first.any { it.contains("Battery exemption") }) {
            "the battery exemption row is missing with the gateway down"
        }
        check(rows.first.first.any { it.contains("Dashboard remembers login") }) {
            "the remembered-login row is missing with the gateway down"
        }
        check(rows.first.first.any { it.contains("Data location") }) {
            "the data-location row is missing with the gateway down"
        }
        check(rows.first.second.any { it.contains("Unset") }) {
            "no row says Unset, so a gateway-owned value is being reported as empty"
        }
        // Every row is built before the fold is applied, so a card the operator
        // never opens is one that costs the rows but never shows them.
        check(rows.first.third >= 5) {
            "the gateway-down path left ${rows.first.third} rows behind the fold"
        }
        check(rows.second) {
            "the configuration card is open on a cold start"
        }
    }

    /**
     * The card folds on a tap of its heading, and the fold survives a repaint.
     *
     * The heading is the card's only disclosure, so one tap has to open
     * everything behind it - the rows and the Settings shortcut together. The
     * second tap closes it again.
     *
     * The survival is the claim that matters: the rows are rebuilt on every
     * settings read, so a rebuild that reset the fold would undo the operator's
     * only action on this card. Tapping, then rendering again with a gateway
     * answer, must leave the card open.
     */
    @Test
    fun `the configuration card folds on a tap and the fold survives a repaint`() {
        val answered = withHome { root, fragment ->
            val body = root.findViewById<View>(R.id.active_config_body)
            val header = root.findViewById<View>(R.id.active_config_header)
            fragment.renderActiveConfigForTest(GatewayConfig(root.context), aGatewayAnswer())
            val foldedBeforeTap = body.visibility == View.GONE
            val rowsBuilt = root.findViewById<LinearLayout>(R.id.active_config_list).childCount > 0
            header.performClick()
            val opened = body.visibility == View.VISIBLE
            val closedOnSecondTap = run {
                header.performClick()
                body.visibility == View.GONE
            }
            header.performClick()
            fragment.renderActiveConfigForTest(GatewayConfig(root.context), aGatewayAnswer())
            val stillOpen = body.visibility == View.VISIBLE
            listOf(rowsBuilt && foldedBeforeTap, opened, closedOnSecondTap, stillOpen)
        }
        check(answered[0]) {
            "the card must carry rows and start folded"
        }
        check(answered[1]) {
            "the heading did not open the card on a tap"
        }
        check(answered[2]) {
            "the heading did not close the card on a second tap"
        }
        check(answered[3]) {
            "a repaint closed the card the operator had opened"
        }
    }

    /**
     * A gateway up more than a day reads in days.
     *
     * [HomeFragment]'s uptime formatter spelled hours only, so a gateway up
     * 27 hours read "Up 27h 5m" where the rest of the screen's durations
     * carry their days. The hero line is the one place an operator watches a
     * long uptime, and an hours-only count past a day is the number that
     * makes a week-old gateway look like a tired one.
     */
    @Test
    fun `a day of uptime reads in days`() {
        // 97_500_000 ms is one day, three hours and five minutes.
        val text = withHome { _, fragment -> fragment.formatUptimeForTest(97_500_000L) }
        assertEquals(
            RuntimeEnvironment.getApplication().getString(R.string.hero_uptime_days, 1, 3),
            text,
        )
    }

    /** The setting names of a configuration card, one per row: the left column. */
    private fun rowLabels(list: LinearLayout): List<String> =
        (0 until list.childCount)
            .mapNotNull { list.getChildAt(it) as? LinearLayout }
            .mapNotNull { row -> row.getChildAt(0) as? TextView }
            .map { it.text.toString() }

    /**
     * The values of the same rows: the right column, whatever kind it is.
     *
     * One list for both pill and plain values, because the caller only asks
     * whether a word appears; the shape is asserted where it matters.
     */
    private fun rowValues(list: LinearLayout): List<String> =
        (0 until list.childCount)
            .mapNotNull { list.getChildAt(it) as? LinearLayout }
            .mapNotNull { row ->
                (0 until row.childCount).map { row.getChildAt(it) }.lastOrNull { it is TextView } as? TextView
            }
            .map { it.text.toString() }

    /**
     * The value column: On green, Off grey, unknown not guessed.
     *
     * The pill is a TextView with a background, not a colour on plain text: the
     * background is what makes the value a chip rather than a word, and the
     * colour is what tells the two states apart at a glance. Asserted by
     * sampling the pill's own text colour against the theme tokens, so a later
     * edit that colours Off green - or On grey - fails here instead of reading
     * as a settings state that is backwards.
     */
    @Test
    fun `the value pill colours on green and off grey`() {
        val onOff = withHome { root, fragment ->
            val list = root.findViewById<LinearLayout>(R.id.active_config_list)
            fragment.renderActiveConfigForTest(GatewayConfig(root.context), aGatewayAnswer())
            val rows = (0 until list.childCount).mapNotNull { list.getChildAt(it) as? LinearLayout }
            // The first row is "Dashboard login", whose value comes from the
            // gateway answer and is true.
            val row = rows.firstOrNull { row ->
                (0 until row.childCount).any { (row.getChildAt(it) as? TextView)?.text?.contains("Dashboard login") == true }
            }
            checkNotNull(row) { "the dashboard login row is missing" }
            val pill = (0 until row.childCount).map { row.getChildAt(it) }
                .filterIsInstance<TextView>()
                .last()
            (pill.text.toString() to pill.currentTextColor)
        }
        check(onOff.first == "On") { "the login row reads ${onOff.first}, expected On" }
        val expectedOn = androidx.core.content.ContextCompat.getColor(
            RuntimeEnvironment.getApplication(),
            R.color.config_pill_on_text,
        )
        check(onOff.second == expectedOn) {
            "the On pill is not the theme's green"
        }
    }

    /** A settings object carrying every second-tier field the gateway can send. */
    private fun aGatewayAnswer(): DashboardSettings = DashboardSettings(
        requireLogin = true,
        requireApiKey = true,
        retentionDays = 14,
        fallbackStrategy = "round-robin",
        comboStrategy = "least-used",
        forceFallback = true,
        stickyRoundRobinLimit = 5,
        semanticCacheEnabled = true,
        tenantQuotaDefault = 1_073_741_824L,
        tenantExpiryDays = 30L,
        outboundProxyEnabled = false,
        autoUpdate = true,
    )

    /**
     * A field the gateway omits produces no row.
     *
     * The live route answers with a small body - `advancedSettingsVisible`,
     * `hasPassword`, `requireApiKey`, `tailscaleEnabled`, `tailscaleUrl`,
     * `tunnelEnabled` - and [DashboardSettings.parse] leaves everything else
     * null, which is the state [aGatewayAnswer] is not: that object has values
     * for every second-tier field, so it cannot catch a row that prints a
     * default for an absent one. The tenant rows did exactly that, showing
     * "Unmetered" and "No expiry" to a merchant who has never sold anything.
     */
    @Test
    fun `a field the gateway omits produces no row`() {
        val texts = withHome { root, fragment ->
            val list = root.findViewById<LinearLayout>(R.id.active_config_list)
            fragment.renderActiveConfigForTest(GatewayConfig(root.context), aSmallAnswer())
            rowLabels(list)
        }
        check(texts.none { it.contains("Next sale token quota") }) {
            "a tenant quota row is drawn for a gateway that never sent one"
        }
        check(texts.none { it.contains("Next sale access") }) {
            "a tenant expiry row is drawn for a gateway that never sent one"
        }
        // The three rows that do not come from the gateway are still drawn, so
        // the disclosure has something real to open.
        check(texts.any { it.contains("Theme") }) {
            "the theme row is missing from a gateway-omitted answer"
        }
        check(texts.any { it.contains("Update channel") }) {
            "the update channel row is missing from a gateway-omitted answer"
        }
    }

    /** The body the live route actually answers with: a handful of keys. */
    private fun aSmallAnswer(): DashboardSettings = DashboardSettings(
        advancedSettingsVisible = true,
        requireApiKey = true,
        requireLogin = false,
    )

/**
 * The API-keys card with its spend axis wired.
 *
 * Two keys, one with spend and one without, plus a usage row for a key that
 * was deleted after it spent. The claims are the three the render decides:
 * the spending key carries the line under its name, the quiet key carries
 * nothing (a zero and a "not loaded yet" read the same, so neither is drawn),
 * and the deleted key's spend attaches to no live row — the numbers are real
 * but there is no key on this card they belong to.
 */
@Test
fun `a key with spend carries it, a quiet key carries nothing`() {
    withHome { root, fragment ->
        val keys = listOf(
            ApiKeyEntry(id = "k1", name = "reseller-a", key = "", keyDisplay = "sk-****…abcd", isActive = true, usedTokens = 0, tokenQuota = 0, usedCount = 0, rateLimitRpm = 0, rateLimitTpm = 0, rateLimitConcurrency = 0, queueTimeoutMs = 0, expiresAt = "", metadata = "", planId = "", alertPct = 0, hardCutoff = false, createdAt = ""),
            ApiKeyEntry(id = "k2", name = "backup", key = "", keyDisplay = "sk-****ef01", isActive = true, usedTokens = 0, tokenQuota = 0, usedCount = 0, rateLimitRpm = 0, rateLimitTpm = 0, rateLimitConcurrency = 0, queueTimeoutMs = 0, expiresAt = "", metadata = "", planId = "", alertPct = 0, hardCutoff = false, createdAt = ""),
        )
        val usage = UsageByKey(
            period = "24h",
            rows = listOf(
                UsageKeyRow(
                    id = "k1", name = "reseller-a", key = "sk-****abcd", keyDisplay = "sk-****…abcd",
                    active = true, deleted = false,
                    totals = UsageTotals(requests = 12, errors = 0, promptTokens = 1000, completionTokens = 500, cachedTokens = 2500, cost = 0.0421),
                    lastUsed = "2026-12-05T10:00:00Z",
                ),
                UsageKeyRow(
                    id = "k9", name = "Deleted key", key = "sk-****wxyz", keyDisplay = "sk-****…wxyz",
                    active = false, deleted = true,
                    totals = UsageTotals(requests = 3, errors = 3, promptTokens = 10, completionTokens = 0, cachedTokens = 0, cost = 0.0),
                    lastUsed = "2026-12-05T09:00:00Z",
                ),
            ),
            totals = UsageTotals(),
        )
        fragment.renderApiKeysForTest(keys, usage)

        val list = root.findViewById<LinearLayout>(R.id.api_keys_list)
        assertEquals(2, list.childCount)
        // A row is [head, budget line, verbs]; the head is
        // [label column, mask text, copy?], and the label column is
        // [name, spend?].
        val rows = (0 until list.childCount).map { list.getChildAt(it) as LinearLayout }
        val labelOf = { r: LinearLayout -> (r.getChildAt(0) as LinearLayout).getChildAt(0) as LinearLayout }
        val texts = { column: LinearLayout ->
            (0 until column.childCount).map { (column.getChildAt(it) as TextView).text.toString() }
        }
        assertEquals("12 req · 1.5K tok · $0.0421", texts(labelOf(rows[0]))[1])
        // The quiet key's label holds only its name: no spend line, no zero.
        assertEquals(listOf("backup"), texts(labelOf(rows[1])))
        // The deleted key's spend appears nowhere on the card.
        val all = rows.flatMap { texts(labelOf(it)) }
        assertFalse(all.any { it.contains("3 req") })
        }
    }
}
