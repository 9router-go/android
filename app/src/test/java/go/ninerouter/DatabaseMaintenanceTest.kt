package go.ninerouter.app

import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Pins the database-maintenance surface: the numbers the gateway reports
 * about its own SQLite file, the two maintenance writes it exposes, the
 * routes they travel, and the formatting the Settings row renders them
 * with.
 *
 * The fixtures are the shapes the upstream handlers write — `repo.
 * GetDatabaseStats` (`internal/db/usage_retention.go`),
 * `HandleVacuumDatabase` and `HandlePruneUsageHistory`
 * (`internal/handlers/dashboard/`) — not an invented convenient one. Every
 * one of these fails silently: a field named differently here parses as 0
 * or "" and the row shows an empty database over a gateway that answered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DatabaseMaintenanceTest {

    /**
     * `POST /api/settings/database/prune` answers the request-details prune with
     * its split: the rows that left, and why each went — the age window and the
     * size window.
     *
     * The split is the whole point of the route, and the reason the app surfaces
     * it beside the usage prune: age means the retention window is doing the work,
     * size means the cap is, and those are two different operator conversations.
     * A field renamed here parses as 0, which reads as "the size cap removed
     * nothing" over a gateway that removed 104 rows that way.
     */
    @Test
    fun `prune details reports the total and the split that produced it`() {
        val result = PruneDetailsResult.from(JSONObject(
            """{"success":true,"pruned":1204,"byAge":1100,"bySize":104}"""
        ))

        assertTrue(result.success)
        assertEquals(1204, result.pruned)
        assertEquals(1100, result.byAge)
        assertEquals(104, result.bySize)
    }

    /**
     * The route is pinned beside the usage prune's, because calling the wrong
     * one still answers 200 with a plausible number — for a table nobody asked
     * about.
     */
    @Test
    fun `prune details travels its own route, not the usage prune's`() {
        val path = DashboardApi::class.java.getDeclaredField("PATH_DATABASE_PRUNE")
            .apply { isAccessible = true }
            .get(null)

        assertEquals("/api/settings/database/prune", path)
    }

    /**
     * A body without the split still parses, because the gateway omits what it
     * did not do, and a missing key is not a zero.
     */
    @Test
    fun `prune details tolerates a body without the split`() {
        val result = PruneDetailsResult.from(JSONObject("""{"success":true,"pruned":7}"""))

        assertEquals(7, result.pruned)
        assertEquals(0, result.byAge)
        assertEquals(0, result.bySize)
    }

    /**
     * `GET /api/settings/database/stats` answers the stats struct verbatim,
     * byte counts included — the two sizes an operator decides with and the
     * two tables the usage pages read.
     */
    @Test
    fun `database stats read the gateway field names`() {
        val payload = JSONObject(
            """
            {
              "databaseSizeBytes": 18744474,
              "reclaimableBytes": 1048576,
              "requestDetailsCount": 120400,
              "usageHistoryCount": 3402110,
              "usageHistoryOldestTimestamp": "2025-12-06T09:14:22Z",
              "usageHistoryNewestTimestamp": "2026-12-06T08:01:07Z"
            }
            """.trimIndent(),
        )

        val stats = DatabaseStats.from(payload)

        assertEquals(18_744_474L, stats.databaseSizeBytes)
        assertEquals(1_048_576L, stats.reclaimableBytes)
        assertEquals(120_400, stats.requestDetailsCount)
        assertEquals(3_402_110, stats.usageHistoryCount)
        assertEquals("2025-12-06T09:14:22Z", stats.usageHistoryOldestTimestamp)
        assertEquals("2026-12-06T08:01:07Z", stats.usageHistoryNewestTimestamp)
    }

    /**
     * A gateway on Postgres has no page metrics to report and still answers
     * the row counts: the missing sizes parse as zero rather than throwing
     * the whole read away.
     */
    @Test
    fun `database stats without the sizing fields keep the row counts`() {
        val stats = DatabaseStats.from(
            JSONObject("""{"requestDetailsCount": 5, "usageHistoryCount": 9}"""),
        )

        assertEquals(0L, stats.databaseSizeBytes)
        assertEquals(0L, stats.reclaimableBytes)
        assertEquals(5, stats.requestDetailsCount)
        assertEquals(9, stats.usageHistoryCount)
    }

    /**
     * Vacuum answers the file as it stands after the rewrite, plus what is
     * still free — the before/after pair that says whether the vacuum did
     * anything.
     */
    @Test
    fun `vacuum answers the size after the run and what is left to reclaim`() {
        val vacuum = VacuumResult.from(
            JSONObject(
                """{"success": true, "databaseSizeBytes": 17694720, "reclaimableBytes": 0}""",
            ),
        )

        assertTrue(vacuum.success)
        assertEquals(17_694_720L, vacuum.databaseSizeBytes)
        assertEquals(0L, vacuum.reclaimableBytes)
    }

    /**
     * Prune answers the ledger rows removed and the token total carried
     * into the per-key budgets they left behind — a count with no carried
     * figure would make a large prune read as a small one.
     */
    @Test
    fun `prune usage answers the rows removed and the tokens carried forward`() {
        val prune = PruneUsageResult.from(
            JSONObject(
                """
                {
                  "success": true, "dryRun": false, "pruned": 84321,
                  "carriedTokens": 1204000, "cutoff": "2026-09-06T00:00:00Z"
                }
                """.trimIndent(),
            ),
        )

        assertTrue(prune.success)
        assertFalse(prune.dryRun)
        assertEquals(84_321, prune.pruned)
        assertEquals(1_204_000L, prune.carriedTokens)
        assertEquals("2026-09-06T00:00:00Z", prune.cutoff)
    }

    /**
     * The three routes are the gateway's spellings (`internal/handlers/
     * router.go`): a renamed path here is a 404 on a gateway that is up,
     * which reads as a broken database rather than a typo.
     */
    @Test
    fun `the maintenance routes are the gateway's own spellings`() {
        assertEquals("/api/settings/database/stats", DashboardApi.PATH_DATABASE_STATS)
        assertEquals("/api/settings/database/vacuum", DashboardApi.PATH_DATABASE_VACUUM)
        assertEquals("/api/settings/database/prune-usage", DashboardApi.PATH_DATABASE_PRUNE_USAGE)
    }

    /**
     * Byte counts render in the unit an operator reads: plain bytes under
     * a KiB, one decimal below ten of a unit and none above.
     */
    @Test
    fun `byte counts render in the unit an operator reads`() {
        assertEquals("0 B", humanBytes(0))
        assertEquals("999 B", humanBytes(999))
        assertEquals("1.0 KB", humanBytes(1_024))
        assertEquals("1.4 MB", humanBytes(1_468_006))
        assertEquals("18 MB", humanBytes(18_744_474))
    }

    /**
     * The reclaimable share is the free pages over the file, rounded, and
     * never outside 0–100 — a gateway reporting more free than allocated
     * must not paint "118% reclaimable".
     */
    @Test
    fun `reclaimable share is the free pages over the file`() {
        assertEquals(0, reclaimablePercent(0, 0))
        assertEquals(0, reclaimablePercent(200, 0))
        assertEquals(6, reclaimablePercent(18_744_474, 1_048_576))
        assertEquals(25, reclaimablePercent(200, 50))
        assertEquals(100, reclaimablePercent(100, 100))
        assertEquals(100, reclaimablePercent(100, 400))
    }

    /**
     * The bug, end to end: a maintenance action paints its outcome on the
     * status line and then calls `setDbActionsInFlight(null)` to re-enable
     * the buttons — which used to write `running.orEmpty()` over the line
     * the same turn had just painted, erasing the outcome before the
     * operator ever saw it, not even for one frame.
     *
     * The action runs against a port with nothing on it: the operator taps
     * maintenance while the gateway is down, which is the everyday case for
     * this screen. The port is pinned rather than the configured default,
     * because a machine with a live gateway on it would answer the call and
     * the test would pass for the wrong reason (§7).
     */
    @Test
    fun `a finished maintenance action leaves its outcome on the status line`() {
        onAClosedPort()
        withSettings { fragment ->
            fragment.pruneRequestDetailsForTest()

            val painted = statusOf(fragment).text.toString()
            check(painted.isNotEmpty()) { "the run never painted a working state: painted=[$painted]" }

            // Completion is the line leaving the working state: the re-enable
            // and the outcome land in the same main-thread resume.
            idleUntil { statusOf(fragment).text.toString() != painted }

            val after = statusOf(fragment).text.toString()
            assertTrue(
                "dbMaintenanceStatus was cleared; the operator sees no outcome. " +
                    "painted=[$painted] after=[$after]",
                after.isNotEmpty(),
            )
            // The buttons came back: re-enabling them was the reason the
            // status line was being written at all.
            assertTrue(
                "the prune-details button stayed inert after the run",
                fragment.requireView().findViewById<View>(R.id.button_db_prune_details).isEnabled,
            )
        }
    }

    /**
     * Points the dashboard client at a port with nothing on it.
     *
     * The configured default is the operator's real gateway, and a test that
     * dialed it would talk to a live database. An ephemeral port is closed by
     * construction: the kernel hands one out only when it is free, and a
     * closed socket is not reused immediately.
     */
    private fun onAClosedPort() {
        val port = ServerSocket(0).use { it.localPort }
        GatewayConfig(RuntimeEnvironment.getApplication()).port = port.toString()
    }

    private fun statusOf(fragment: SettingsFragment): TextView =
        fragment.requireView().findViewById(R.id.db_maintenance_status)

    /**
     * The prune confirmations group their counts the US way even on a phone
     * whose locale writes the separator as a dot.
     *
     * The two strings carried `%,d`, which `getString` formats through the
     * resource configuration's locale: on an id, de or fr phone
     * `Pruned 12.345 usage rows.` sat beside the US-pinned figures every
     * other card on the same screen draws. The resources now carry `%s` and
     * the call sites group through `usGroup`, the helper the sibling
     * RequestDetailsSection row already uses.
     *
     * Proven under the Indonesian resource configuration, where the old
     * sentence read `Pruned 12.345 usage rows.`
     */
    @Test
    @Config(qualifiers = "id")
    fun `the prune confirmations keep US grouping on a dot-separator phone`() {
        serveOnALoopback("""{"success":true,"dryRun":false,"pruned":12345,
            "byAge":11000,"bySize":1345,"carriedTokens":1204000,
            "cutoff":"2026-09-06T00:00:00Z"}""")
        withSettings { fragment ->
            // The fragment's own prune, driven against the loopback gateway.
            fragment.pruneUsageHistoryForTest()

            val painted = idleUntilPainted(fragment) { it.contains("Pruned") }
            check(painted.contains("12,345")) { "usage prune grouped with a dot: $painted" }
            check(!painted.contains("12.345")) { "the dot separator survived: $painted" }
        }
    }

    private lateinit var app: android.content.Context
    private var loopback: ServerSocket? = null
    private var loopbackWorker: java.util.concurrent.ExecutorService? = null
    private var serveLoop = true

    @Before
    fun rememberApp() {
        app = RuntimeEnvironment.getApplication()
    }

    @After
    fun stopLoopback() {
        serveLoop = false
        loopback?.close()
        loopbackWorker?.shutdownNow()
        // Leave the production defaults behind: these preferences are shared
        // with every other test class in this JVM.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    /**
     * Answers every request — the prune and the stats re-read alike — with
     * [reply], and points the dashboard client at it.
     */
    private fun serveOnALoopback(reply: String) {
        loopbackWorker?.shutdownNow()
        val worker = Executors.newSingleThreadExecutor()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        serveLoop = true
        loopbackWorker = worker
        loopback = server
        worker.execute {
            while (serveLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    sock.getInputStream().bufferedReader().let { reader ->
                        while (true) if (reader.readLine().isNullOrEmpty()) break
                    }
                    val bytes = reply.toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 200 X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + bytes,
                    )
                }
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
    }

    /** The status line once [painted] holds of it, or the line as it stands. */
    private fun idleUntilPainted(fragment: SettingsFragment, painted: (String) -> Boolean): String {
        idleUntil { painted(statusOf(fragment).text.toString()) }
        return statusOf(fragment).text.toString()
    }

    /** Attaches [SettingsFragment] the way the app does; see MergeIntoActiveOrderTest.withSettings. */
    private fun withSettings(body: (SettingsFragment) -> Unit) {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = SettingsFragment()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
        body(fragment)
        controller.pause().stop().destroy()
    }

    /**
     * Runs the main looper until [done] holds, or gives up after five seconds.
     *
     * The call finishes on a worker thread and resumes on the main looper, so
     * a single `idle()` can return before the resume is even posted. The bound
     * is a ceiling, not a wait: the polled condition is the observable outcome
     * itself, so a pass needs no time to elapse and a fail reads as a failed
     * assertion rather than a hang.
     */
    private fun idleUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!done()) Thread.sleep(5)
        }
    }
}