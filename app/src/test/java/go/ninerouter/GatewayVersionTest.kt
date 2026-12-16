package go.ninerouter.app

import android.view.View
import android.widget.TextView
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The About screen's newer-gateway row, from the gateway's cached version info.
 *
 * The row is the one signal the app was missing: it reports the release the
 * gateway is running and whether its own updater has seen a newer one. Both
 * halves are invisible at runtime in a way a screenshot hides — a flag the
 * app takes at face value offers a downgrade, and a row drawn from an
 * unanswered read claims an up-to-date gateway that never said so.
 *
 * The ordering is proved through the parser, not only through the comparator,
 * because the row's truth is the parser's: an experimental build numbered
 * past nine (`exp.9` after `exp.13` as text) is the case the gateway ships.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayVersionTest {

    // ── the route ─────────────────────────────────────────────────────

    @Test
    fun `versionUrl pins the gateway's version route`() {
        // GET /api/version is public (internal/handlers/router.go: the
        // dashboard's Sidebar polls it before any session exists) and answers
        // the updater's cached UpdateInfo. The app reads the cache only — the
        // check that fills it and the self-update it can trigger stay with
        // the gateway's own dashboard.
        assertEquals("/api/version", DashboardApi.versionUrl())
        assertEquals("/api/version/status", DashboardApi.versionStatusUrl())
    }

    // ── the updater status ───────────────────────────────────────────
    //
    // The cached read names the newest release and nothing about the check
    // that produced it, so a row drawn from it alone cannot tell a gateway
    // that is checking right now from one that last checked yesterday. The
    // status route is the answer to that question, and these pin both halves
    // of it: the route the app asks, and the fields it reads.

    @Test
    fun `an in-progress check parses the updater status`() {
        val status = GatewayUpdateStatus.from(
            JSONObject(
                """
                {
                  "currentVersion":"1.9.18-exp.13",
                  "updateInProgress":true,
                  "lastCheckTime":"2026-12-16T04:00:00Z",
                  "autoUpdateEnabled":false,
                  "checkInterval":"6h0m0s"
                }
                """.trimIndent(),
            ),
        )

        assertTrue(status.updateInProgress)
        assertEquals("2026-12-16T04:00:00Z", status.lastCheckTime)
        assertFalse(status.autoUpdateEnabled)
    }

    @Test
    fun `an idle status is not a check in progress`() {
        val status = GatewayUpdateStatus.from(
            JSONObject("""{"updateInProgress":false,"autoUpdateEnabled":true}"""),
        )

        assertFalse(status.updateInProgress)
        assertTrue(status.autoUpdateEnabled)
    }

    @Test
    fun `a gateway that never checked carries an empty last-check stamp`() {
        // updater.GetStatus leaves lastCheckTime empty before the first
        // check, and the row must not print a zero time for it.
        val status = GatewayUpdateStatus.from(
            JSONObject("""{"updateInProgress":true}"""),
        )

        assertEquals("", status.lastCheckTime)
        assertFalse(status.autoUpdateEnabled)
    }

    @Test
    fun `a check in progress paints the About row instead of the cached answer`() {
        withAbout { _, about ->
            about.showGatewayUpdate(
                GatewayVersion(
                    currentVersion = "1.9.18-exp.13",
                    latestVersion = "1.9.19",
                    hasUpdate = true,
                ),
                GatewayUpdateStatus(
                    updateInProgress = true,
                    lastCheckTime = "2026-12-16T04:00:00Z",
                    autoUpdateEnabled = true,
                ),
            )

            val row = updateRow(about)
            assertEquals(View.VISIBLE, row.visibility)
            assertEquals("Checking for a gateway update…", row.text.toString())
            // The check is running: nothing to tap to while it is.
            assertFalse(row.hasOnClickListeners())
        }
    }

    // ── the parser ────────────────────────────────────────────────────

    @Test
    fun `a cached info with an update parses the running and the newest release`() {
        val info = GatewayVersion.from(
            JSONObject(
                """
                {
                  "currentVersion":"1.9.18-exp.7",
                  "latestVersion":"1.9.18-exp.13",
                  "hasUpdate":true,
                  "goVersion":"go1.24.0",
                  "os":"android",
                  "arch":"arm64",
                  "checkedAt":"2026-12-06T00:00:00Z"
                }
                """.trimIndent(),
            ),
        )

        assertEquals("1.9.18-exp.7", info.currentVersion)
        assertEquals("1.9.18-exp.13", info.latestVersion)
        assertTrue(info.hasUpdate)
        assertTrue(info.hasNewer)
    }

    @Test
    fun `hasUpdate false is no update even when the body names a newer release`() {
        // The gateway's cache is the source of the flag: a body that says
        // false has found nothing, whatever else it carries.
        val info = GatewayVersion.from(
            JSONObject(
                """{"currentVersion":"1.9.18","latestVersion":"1.9.19","hasUpdate":false}""",
            ),
        )

        assertFalse(info.hasNewer)
    }

    @Test
    fun `an absent latestVersion is no update`() {
        // The default the gateway answers before any check ran carries no
        // latestVersion at all, so there is no release to name.
        val info = GatewayVersion.from(
            JSONObject("""{"currentVersion":"1.9.18","hasUpdate":true}"""),
        )

        assertEquals("", info.latestVersion)
        assertFalse(info.hasNewer)
    }

    @Test
    fun `an empty body is no update`() {
        val info = GatewayVersion.from(JSONObject("{}"))

        assertEquals("", info.currentVersion)
        assertFalse(info.hasUpdate)
        assertFalse(info.hasNewer)
    }

    // ── the ordering the row decides with ─────────────────────────────
    //
    // The gateway's flag is not taken at face value: the app's own
    // comparator — the one the release-list path already sorts with —
    // decides the row, and these are the orderings a plain string compare
    // gets backwards.

    @Test
    fun `a later experimental build is newer than an earlier one on the same base`() {
        val info = GatewayVersion.from(
            JSONObject(
                """{"currentVersion":"1.9.18-exp.7","latestVersion":"1.9.18-exp.13","hasUpdate":true}""",
            ),
        )

        assertTrue(info.hasNewer)
    }

    @Test
    fun `an older experimental build is not offered as an update`() {
        // "exp.9" sorts after "exp.13" as text; semver — and the row — put
        // exp.9 first. Without the app's own compare this row offers the
        // downgrade the gateway's flag alone would allow.
        val info = GatewayVersion.from(
            JSONObject(
                """{"currentVersion":"1.9.18-exp.13","latestVersion":"1.9.18-exp.9","hasUpdate":true}""",
            ),
        )

        assertFalse(info.hasNewer)
    }

    @Test
    fun `a stable release outranks the experimental builds of the same base`() {
        val info = GatewayVersion.from(
            JSONObject(
                """{"currentVersion":"1.9.18-exp.7","latestVersion":"1.9.18","hasUpdate":true}""",
            ),
        )

        assertTrue(info.hasNewer)
    }

    @Test
    fun `the running release itself is not an update`() {
        val info = GatewayVersion.from(
            JSONObject(
                """{"currentVersion":"1.9.18-exp.13","latestVersion":"1.9.18-exp.13","hasUpdate":true}""",
            ),
        )

        assertFalse(info.hasNewer)
    }

    // ── the About row's two states ────────────────────────────────────
    //
    // Opened through the real host activity, because the row's link is the
    // host's own navigation: a layout inflation proves the view exists, not
    // that a tap reaches the screen holding the binary update.

    private fun withAbout(body: (AppHostActivity, AboutFragment) -> Unit) {
        val controller: ActivityController<AppHostActivity> =
            Robolectric.buildActivity(AppHostActivity::class.java).setup()
        val activity = controller.get()
        activity.showAppScreen(AppHostActivity.AppScreen.ABOUT)
        activity.supportFragmentManager.executePendingTransactions()
        val about = activity.supportFragmentManager
            .findFragmentById(R.id.host_container) as AboutFragment
        body(activity, about)
        controller.close()
    }

    private fun updateRow(about: AboutFragment): TextView =
        about.requireView().findViewById(R.id.about_gateway_update)

    @Test
    fun `a newer gateway row names the release and links to the settings update`() {
        withAbout { activity, about ->
            about.showGatewayUpdate(
                GatewayVersion(
                    currentVersion = "1.9.18-exp.7",
                    latestVersion = "1.9.19",
                    hasUpdate = true,
                ),
            )

            val row = updateRow(about)
            assertEquals(View.VISIBLE, row.visibility)
            assertEquals("Newer gateway available: 1.9.19 — tap to update", row.text.toString())
            assertTrue(row.hasOnClickListeners())

            row.performClick()
            activity.supportFragmentManager.executePendingTransactions()
            // The update itself lives on Settings: the row is the signal, the
            // Settings screen is where the binary is staged.
            assertTrue(
                activity.supportFragmentManager
                    .findFragmentById(R.id.host_container) is SettingsFragment,
            )
        }
    }

    @Test
    fun `an up-to-date gateway row says so and is not a link`() {
        withAbout { _, about ->
            about.showGatewayUpdate(
                GatewayVersion(
                    currentVersion = "1.9.19",
                    latestVersion = "1.9.19",
                    hasUpdate = false,
                ),
            )

            val row = updateRow(about)
            assertEquals(View.VISIBLE, row.visibility)
            assertEquals("Gateway up to date", row.text.toString())
            assertFalse(row.hasOnClickListeners())
        }
    }

    @Test
    fun `a gateway that does not answer leaves the row hidden`() {
        withAbout { _, about ->
            about.showGatewayUpdate(null)

            val row = updateRow(about)
            assertEquals(View.GONE, row.visibility)
        }
    }
}