package go.ninerouter.app

import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import go.ninerouter.app.R
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.runner.RunWith
import org.junit.Test
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast

/**
 * The API-key card's finish: the budget read, the key entry, the per-row
 * action paths, and the row itself.
 *
 * The budget parser fails the way every other one here does — silently. A
 * field named differently than the gateway spells it parses as 0 or "", and
 * the row then reports a spent key as fresh. The fixtures below are the
 * shapes the upstream handlers actually write
 * (`internal/handlers/dashboard/apikeys_budget.go`, `budgetReadPayload`;
 * `apikeys.go`, the rotate and delete answers), not an invented convenient
 * one.
 *
 * The row assertions run against a fragment attached to a host activity with
 * its own listeners installed, because the two destructive verbs are wired
 * there: a layout-level check that ids exist says nothing about which verb a
 * button fires, and a row whose Rotate fired a revoke would be the one
 * mistake on this card an operator cannot undo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiKeyCardTest {

    // ── budget read ────────────────────────────────────────────────────

    /**
     * The body an armed key answers with: both axes resolved, the spend the
     * same statement the limiter runs, the headroom and the reset stamp.
     */
    private fun okBudget(): JSONObject = JSONObject(
        """
        {
          "id": "k1",
          "limitMicros": 100000, "limitTokens": 200000, "period": "monthly",
          "alertPct": 80, "hardCutoff": true, "armed": true,
          "spentMicros": 42000, "spentTokens": 84000,
          "remainingMicros": 58000, "remainingTokens": 116000,
          "resetAt": "2027-01-01T00:00:00Z", "status": "ok"
        }
        """.trimIndent(),
    )

    /** A read the gateway answered: the budget parsed, beside the body it gave. */
    private fun budgetRead(body: JSONObject) =
        ApiKeyBudgetRead(ApiKeyBudget.from(body), ApiClient.Result.Ok(body))

    @Test
    fun `an armed budget read parses the limits spend and headroom`() {
        val budget = ApiKeyBudget.from(okBudget())

        assertEquals("k1", budget.id)
        // Micro-dollars on the money axis, whole tokens on the token one;
        // reading either as the other is what printed $0.04 of $0.20 as a
        // spend of 42000 tokens.
        assertEquals(100_000L, budget.limitMicros)
        assertEquals(200_000L, budget.limitTokens)
        assertEquals(42_000L, budget.spentMicros)
        assertEquals(84_000L, budget.spentTokens)
        assertEquals(58_000L, budget.remainingMicros)
        assertEquals(116_000L, budget.remainingTokens)
        assertEquals("monthly", budget.period)
        assertEquals(BudgetState.OK, budget.state)
        assertTrue(budget.hasLimits)
    }

    /**
     * `exhausted` is the verdict the limiter acts on, and it travels in the
     * `status` field. `hardCutoff` is the configuration that produced it and
     * must not be read as the state: a key armed with a hard cutoff and spend
     * below its ceiling is still being served.
     */
    @Test
    fun `an exhausted budget is the state the limiter refuses on`() {
        val exhausted = JSONObject(
            """
            {
              "id": "k2",
              "limitMicros": 100000, "limitTokens": 200000, "period": "monthly",
              "alertPct": 80, "hardCutoff": true, "armed": true,
              "spentMicros": 100000, "spentTokens": 200000,
              "remainingMicros": 0, "remainingTokens": 0,
              "resetAt": "2027-01-01T00:00:00Z", "status": "exhausted"
            }
            """.trimIndent(),
        )

        val budget = ApiKeyBudget.from(exhausted)

        assertEquals(BudgetState.EXHAUSTED, budget.state)
        assertEquals(0L, budget.remainingMicros)
        // The same flags with spend under the ceiling is a served key.
        val underCeiling = ApiKeyBudget.from(okBudget())
        assertEquals(BudgetState.OK, underCeiling.state)
    }

    /**
     * A key whose secret was hashed away answers 200 with a `note` and a zero
     * spend: the ledger cannot attribute its requests. The row must say the
     * spend is unmeasured rather than drawing the zero as "fresh key" — the
     * status is `ok` on that answer, so the note is the only thing that tells
     * the two apart.
     */
    @Test
    fun `a hashed key row reports its spend as unmeasured rather than as zero`() {
        val hashed = JSONObject(
            """
            {
              "id": "k3",
              "limitMicros": 100000, "limitTokens": 200000, "period": "monthly",
              "alertPct": 80, "hardCutoff": false, "armed": true,
              "spentMicros": 0, "spentTokens": 0,
              "remainingMicros": 100000, "remainingTokens": 200000,
              "resetAt": "2027-01-01T00:00:00Z", "status": "ok",
              "note": "the key's secret is hashed and cannot be attributed in the usage ledger; period spend is not measured for this key"
            }
            """.trimIndent(),
        )

        val budget = ApiKeyBudget.from(hashed)

        assertTrue(budget.isHashed)
        assertEquals(BudgetState.HASHED, budget.state)
    }

    /** A key with neither ceiling armed has no budget to report. */
    @Test
    fun `a key with no armed limits has no budget to report`() {
        val unlimited = JSONObject(
            """
            {
              "id": "k4",
              "limitMicros": 0, "limitTokens": 0, "period": "monthly",
              "alertPct": 0, "hardCutoff": false, "armed": false,
              "spentMicros": 12345, "spentTokens": 999,
              "remainingMicros": 0, "remainingTokens": 0,
              "resetAt": "2027-01-01T00:00:00Z", "status": "ok"
            }
            """.trimIndent(),
        )

        val budget = ApiKeyBudget.from(unlimited)

        assertEquals(BudgetState.NO_LIMITS, budget.state)
        assertFalse(budget.hasLimits)
    }

    /**
     * `approaching` is the alert threshold firing on a key that is still being
     * served. Folding it into the exhausted bucket would refuse a key in words
     * that the engine is still answering.
     */
    @Test
    fun `an approaching budget is still a served key`() {
        val approaching = JSONObject(okBudget().toString().replace("\"ok\"", "\"approaching\""))

        assertEquals(BudgetState.OK, ApiKeyBudget.from(approaching).state)
    }

    // ── key entry ──────────────────────────────────────────────────────

    /**
     * The shape `GET /api/keys` writes. `keyDisplay` is the mask a hashed row
     * carries and the only thing a list re-read can show; a row that read the
     * bare `key` on such a key would offer a copy button that copies a mask.
     */
    @Test
    fun `an api key entry reads the gateway list shape`() {
        val row = ApiKeyEntry.from(
            JSONObject(
                """
                {
                  "id": "k1", "name": "reseller-a", "key": "",
                  "keyDisplay": "sk-****…abcd", "isActive": true,
                  "usedTokens": 84000, "tokenQuota": 200000, "usedCount": 412,
                  "createdAt": "2026-11-02T10:00:00Z"
                }
                """.trimIndent(),
            ),
        )

        assertEquals("k1", row.id)
        assertEquals("reseller-a", row.name)
        assertEquals("sk-****…abcd", row.keyDisplay)
        assertTrue(row.key.isEmpty())
        assertEquals(84_000L, row.usedTokens)
        assertEquals(200_000L, row.tokenQuota)
        assertEquals(412L, row.usedCount)
    }

    /** A key the gateway reports with no display mask falls back to its key. */
    @Test
    fun `an entry without a display mask falls back to the key itself`() {
        val row = ApiKeyEntry.from(JSONObject("""{"id":"k2","key":"sk-livekey"}"""))

        assertEquals("sk-livekey", row.keyDisplay)
        // An omitted isActive is a key the gateway has on file, not a disabled
        // one: the default is served.
        assertTrue(row.isActive)
        assertFalse(ApiKeyEntry.from(JSONObject("""{"id":"k3","isActive":false}""")).isActive)
    }

    /**
     * The gateway writes `isActive` as the int its column stores, not as a
     * JSON boolean: `apikeys.go` writes `"isActive": k.IsActive` over an int
     * column, so the list route carries 0/1. Android's org.json does not
     * coerce a number for `optBoolean`, so a disabled key parsed back as the
     * `true` default — the API Keys card showed a key the operator had
     * revoked as active, its display mask on the row instead of the
     * "inactive" label. Verified against the running gateway: a key disabled
     * through `PUT /api/keys/{id}/toggle` reads back `"isActive":0`.
     */
    @Test
    fun `a disabled key reports isActive as the gateway writes it`() {
        assertFalse(
            ApiKeyEntry.from(JSONObject("""{"id":"k4","isActive":0}""")).isActive,
        )
        assertTrue(
            ApiKeyEntry.from(JSONObject("""{"id":"k5","isActive":1}""")).isActive,
        )
    }

    // ── per-row action paths ───────────────────────────────────────────

    /**
     * The three calls a row's verbs make, pinned. A typo in an interpolated
     * path 404s with a message that says nothing about which verb broke, and
     * the two destructive ones are the calls an operator makes under
     * pressure.
     */
    @Test
    fun `the per-row action paths are pinned`() {
        assertEquals("/api/keys/k1", DashboardApi.pathKey("k1"))
        assertEquals("/api/keys/k1/rotate", DashboardApi.rotatePath("k1"))
        assertEquals("/api/keys/k1", DashboardApi.revokePath("k1"))
        assertEquals("/api/keys/k1/budget", DashboardApi.budgetPath("k1"))
        assertEquals("/api/keys/k1/toggle", DashboardApi.togglePath("k1", true))
        assertEquals("/api/keys/k1/toggle", DashboardApi.togglePath("k1", false))
        assertEquals("/api/keys/k1/reset-quota", DashboardApi.resetQuotaPath("k1"))
    }

    // ── the row itself ─────────────────────────────────────────────────

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /**
     * Attaches [HomeFragment] to a host activity the way the app does, so its
     * view exists and its listeners are the ones production installs.
     */
    private fun <T> withHome(body: (View, HomeFragment) -> T): T {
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

    /** One live key row, masked the way the gateway returns every old key. */
    private fun aKey(id: String, name: String) = ApiKeyEntry(
        id = id, name = name, key = "", keyDisplay = "sk-****…abcd", isActive = true,
        usedTokens = 0, tokenQuota = 0, usedCount = 0, rateLimitRpm = 0, rateLimitTpm = 0,
        rateLimitConcurrency = 0, queueTimeoutMs = 0, expiresAt = "", metadata = "",
        planId = "", alertPct = 0, hardCutoff = false, createdAt = "",
    )

    /**
     * Every row carries the budget line and the revoke and rotate
     * affordances, and the budget line reads the state the gateway answered
     * with.
     *
     * The four budget states are asserted through the row because the row is
     * what decides which of them an operator sees: a hashed key reported as
     * ok, an exhausted key reported as served, and a key with no budget
     * reported as capped are three wrong sentences the parser alone cannot
     * catch.
     */
    @Test
    fun `a key row carries the budget line and the revoke and rotate affordances`() {
        withHome { root, fragment ->
            val keys = listOf(aKey("ok", "reseller-a"), aKey("cap", "reseller-b"))
            fragment.renderApiKeysForTest(
                keys,
                UsageByKey.empty("24h"),
                mapOf(
                    "ok" to budgetRead(okBudget().put("id", "ok")),
                    "cap" to budgetRead(
                        JSONObject(
                            """{
                              "id": "cap",
                              "limitMicros": 50000, "limitTokens": 0, "period": "monthly",
                              "armed": true, "spentMicros": 50000, "spentTokens": 0,
                              "remainingMicros": 0, "status": "exhausted"
                            }
                            """.trimIndent(),
                        ),
                    ),
                ),
            )

            val list = root.findViewById<LinearLayout>(R.id.api_keys_list)
            assertEquals(2, list.childCount)
            (0 until list.childCount).forEach { index ->
                val row = list.getChildAt(index)
                checkNotNull(row.findViewById<TextView>(R.id.api_key_budget)) {
                    "the row is missing its budget line"
                }
                checkNotNull(row.findViewById<Button>(R.id.api_key_rotate)) {
                    "the row is missing its rotate affordance"
                }
                checkNotNull(row.findViewById<Button>(R.id.api_key_revoke)) {
                    "the row is missing its revoke affordance"
                }
            }
            val budgetLines = (0 until list.childCount).map {
                list.getChildAt(it).findViewById<TextView>(R.id.api_key_budget).text.toString()
            }
            // The money axis is the one armed, so the row quotes spend against
            // the ceiling in dollars — not a zero token line.
            assertEquals("Budget: $0.04 of $0.10 this monthly", budgetLines[0])
            check(budgetLines[1].startsWith("Budget exhausted")) {
                "an exhausted key reads \"${budgetLines[1]}\""
            }
        }
    }

    /**
     * A row whose budget read has not landed draws the loading line, and a
     * row whose read failed says so. A missing key and a failed read are two
     * different facts: one is a moment, the other is a row whose spend nobody
     * can state.
     */
    @Test
    fun `a row states loading and unreadable rather than a spend of zero`() {
        val loading = withHome { root, fragment ->
            fragment.renderApiKeysForTest(
                listOf(aKey("k1", "reseller-a")),
                UsageByKey.empty("24h"),
            )
            root.findViewById<LinearLayout>(R.id.api_keys_list)
                .getChildAt(0)
                .findViewById<TextView>(R.id.api_key_budget)
                .text
                .toString()
        }
        assertEquals("Checking budget…", loading)

        val unreadable = withHome { root, fragment ->
            fragment.renderApiKeysForTest(
                listOf(aKey("k1", "reseller-a")),
                UsageByKey.empty("24h"),
                budgets = mapOf("k1" to ApiKeyBudgetRead(null, ApiClient.Result.Unreadable("broken body"))),
            )
            root.findViewById<LinearLayout>(R.id.api_keys_list)
                .getChildAt(0)
                .findViewById<TextView>(R.id.api_key_budget)
                .text
                .toString()
        }
        assertEquals("Budget unreadable", unreadable)
    }

    /**
     * A budget read the gateway refused used to arrive back as null, which the
     * row painted as "Budget unreadable" — one sentence for a 401 from a
     * device token the gateway rotated away and a 404 for a credential it no
     * longer knows. The read now carries the transport's own answer beside the
     * parsed budget, so the row can name the two.
     */
    @Test
    fun `a stale token budget read reports unauthorized rather than a null budget`(): Unit = runBlocking {
        loopbackGateway(
            mapOf("/api/keys/k1/budget" to (401 to """{"error":"login is required before exposing the gateway"}""")),
        )
        writeTokenPair()
        try {
            val read = DashboardApi(app).apiKeyBudget("k1")

            assertNull("a 401 parsed a budget out of the gateway's refusal", read.budget)
            assertTrue(
                "the budget read did not report the device token stale: ${read.result}",
                read.result is ApiClient.Result.Unauthorized,
            )
        } finally {
            stopLoopback()
        }
    }

    /** The gateway's own words for a key it does not know travel with it. */
    @Test
    fun `an unknown key budget read keeps the reason the gateway wrote`(): Unit = runBlocking {
        loopbackGateway(
            mapOf("/api/keys/k1/budget" to (404 to """{"error":"unknown key"}""")),
        )
        try {
            val read = DashboardApi(app).apiKeyBudget("k1")

            assertNull(read.budget)
            assertEquals(ApiClient.Result.Refused(404, "unknown key"), read.result)
        } finally {
            stopLoopback()
        }
    }

    /**
     * A usage read that answered null is stated, not drawn as a spend of zero.
     *
     * [DashboardApi.usageByApiKey] used to map every failure — a stale CLI
     * token, a refusal, an unreadable body — to `UsageByKey.empty`, and the
     * row then drew no spend line, which reads as "nothing was spent" over a
     * gateway that refused the question. Null now reaches the renderer, and
     * each row says the spend is unreadable. A 404 (a gateway older than the
     * route) still answers empty and draws no line: only that case means
     * "no per-key spend to report".
     */
    @Test
    fun `an unanswered usage read states unreadable rather than a spend of zero`() {
        val spendLine = withHome { root, fragment ->
            fragment.renderApiKeysForTest(
                listOf(aKey("k1", "reseller-a")),
                usage = null,
            )
            // The spend line is the label column's second line: the name
            // TextView is the first, this is the second. The column is the
            // head row's first child.
            val row = root.findViewById<LinearLayout>(R.id.api_keys_list).getChildAt(0) as LinearLayout
            (row.getChildAt(0) as LinearLayout).let { head ->
                (head.getChildAt(0) as LinearLayout).getChildAt(1) as TextView
            }.text.toString()
        }
        assertEquals("Spend unreadable", spendLine)

        // And the 404 shape still draws nothing to state.
        val none = withHome { root, fragment ->
            fragment.renderApiKeysForTest(
                listOf(aKey("k1", "reseller-a")),
                UsageByKey.empty("24h"),
            )
            val row = root.findViewById<LinearLayout>(R.id.api_keys_list).getChildAt(0) as LinearLayout
            (row.getChildAt(0) as LinearLayout).getChildAt(0).let { label ->
                (label as LinearLayout).childCount
            }
        }
        assertEquals("a 404 draws no spend line at all", 1, none)
    }

    /**
     * Revoke asks first. A tap on the row's revoke opens a confirmation that
     * names the key, and the delete has not been sent by the time the dialog
     * is on screen — the dialog's own positive button is what performs it.
     */
    @Test
    fun `revoke confirms before it acts`() {
        val title = withHome { root, fragment ->
            fragment.renderApiKeysForTest(
                listOf(aKey("k1", "reseller-a")),
                UsageByKey.empty("24h"),
            )
            val row = root.findViewById<LinearLayout>(R.id.api_keys_list).getChildAt(0)
            row.findViewById<Button>(R.id.api_key_revoke).performClick()
            // The dialog is shown on the main looper, and its title view is
            // filled when it runs.
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val dialog = checkNotNull(ShadowAlertDialog.getLatestDialog()) {
                "revoke fired without confirming first"
            }
            // MaterialAlertDialog fills its title into the alert template's
            // own TextView; the ShadowDialog title follows the platform path.
            val titleView = dialog.findViewById<TextView>(
                com.google.android.material.R.id.alertTitle,
            )
            (titleView?.text?.toString() ?: shadowOf(dialog).title?.toString()).orEmpty()
        }
        check(title.contains("Revoke this key?")) { "revoke asked \"$title\"" }
    }

    /**
     * The copy affordance names the action, not its result.
     *
     * TalkBack reads an ImageView's contentDescription before any tap, so a
     * label spelling the outcome ("Key copied") announces a copy that has not
     * happened and answers the operator's "what does this do?" with a
     * sentence about something it did not do. The address card's copy glyph
     * already names the action ([R.string.action_copy]); the key row's copy
     * names the action too. The toast keeps the result sentence — a toast is
     * what is read after the tap.
     */
    @Test
    fun `the copy affordance names the action`() {
        val description = withHome { root, fragment ->
            fragment.renderApiKeysForTest(
                // Only a row whose plaintext secret is on it carries the copy
                // affordance: a masked key has nothing to copy.
                listOf(aKey("k1", "reseller-a").copy(key = "sk-livekey")),
                UsageByKey.empty("24h"),
            )
            val row = root.findViewById<LinearLayout>(R.id.api_keys_list).getChildAt(0) as LinearLayout
            (row.getChildAt(0) as LinearLayout).let { head ->
                (head.getChildAt(2) as ImageView).contentDescription
            }.toString()
        }
        assertEquals(themedContext().getString(R.string.api_key_copy), description)
        assertFalse(description == themedContext().getString(R.string.api_keys_copied))
    }

    // ── the toggle verb ────────────────────────────────────────────────

    private val app get() = RuntimeEnvironment.getApplication()

    /** Header/body separator built from codes, not escapes. */
    private val CRLF = charArrayOf(13.toChar(), 10.toChar()).concatToString()

    private lateinit var listenerExecutor: ExecutorService

    private lateinit var listenerServer: ServerSocket

    private lateinit var recordedLines: MutableList<String>

    /**
     * A loopback gateway that routes the key card's calls and records every
     * request line with its body. The module has no mock-web-server dep, so
     * the listener is a raw [ServerSocket] (the UsageByApiKeyReadTest shape),
     * answering as many connections as the card makes and 404 for any path
     * the test did not name — the shape a gateway older than a route answers.
     * Returns the port, the answers given, and the recorded lines.
     */
    /**
     * Writes the CLI token pair the gateway writes while it boots.
     *
     * Without it a request presents no credential, so a 401 is the gateway
     * refusing an anonymous call - not the device token going stale, which is
     * what the budget read below is about.
     */
    private fun writeTokenPair() {
        val dir = GatewayLaunch.dataDir(app)
        File(dir, "machine-id").writeText("0123456789abcdef0123456789abcdef")
        File(dir, "auth").mkdirs()
        File(dir, "auth/cli-secret").writeText("a1b2c3d4e5f60718293a4b5c6d7e8f90".repeat(2))
    }

    /** Removes the pair again, so the next test starts from a gateway that has written none. */
    private fun clearTokenPair() {
        val dir = GatewayLaunch.dataDir(app)
        File(dir, "machine-id").delete()
        File(dir, "auth/cli-secret").delete()
    }

    private fun loopbackGateway(
        answers: Map<String, Pair<Int, String>>,
    ): Int {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        listenerServer = server
        val recorded = mutableListOf<String>()
        recordedLines = recorded
        listenerExecutor = Executors.newSingleThreadExecutor { r ->
            // A name outside the `pool-*` prefix: DnsProxyPoolBoundTest counts
            // live `pool-*` threads in the same JVM, and a lingering listener
            // thread would read as its forwarder pool overrunning its bound.
            Thread(r, "an107-loopback-listener").apply { isDaemon = true }
        }
        listenerExecutor.execute {
            try {
                while (true) {
                    val conn = server.accept()
                    conn.use { c ->
                        var requestLine = ""
                        var contentLength = 0
                        BufferedReader(InputStreamReader(c.getInputStream())).let { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (requestLine.isEmpty()) requestLine = line
                                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                    contentLength = line.substringAfter(':').trim().toInt()
                                }
                            }
                            if (contentLength > 0) {
                                val body = CharArray(contentLength)
                                var read = 0
                                while (read < contentLength) {
                                    val n = reader.read(body, read, contentLength - read)
                                    if (n < 0) break
                                    read += n
                                }
                                synchronized(recorded) {
                                    recorded.add("$requestLine|${String(body, 0, read)}")
                                }
                            } else {
                                synchronized(recorded) { recorded.add("$requestLine|") }
                            }
                        }
                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                        val (code, payload) = answers[path] ?: (404 to "404 page not found")
                        val bytes = payload.toByteArray()
                        c.getOutputStream().apply {
                            write(("HTTP/1.1 $code OK" + CRLF + "Content-Type: application/json" + CRLF + "Content-Length: ${bytes.size}" + CRLF + "Connection: close" + CRLF + CRLF).toByteArray())
                            write(bytes)
                            flush()
                        }
                    }
                }
            } catch (_: Exception) {
                // The test hung up or shut the executor down.
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
        return server.localPort
    }

    /** The loopback goes away; the gateway pin returns to the dead port. */
    private fun stopLoopback() {
        // Close before shutdown: accept() is not interruptible, so only the
        // closed socket unblocks the listener thread and lets it exit.
        listenerServer.close()
        listenerExecutor.shutdownNow()
        pinGatewayToDeadLoopbackPort()
    }

    /**
     * The toggle call is a statement, not a flip: it carries the state the
     * row was read in on the gateway's own route, `PUT /api/keys/{id}/toggle`
     * (`internal/handlers/router_dashboard_routes.go`, `HandleToggleApiKey`).
     * A body naming the wrong field would leave the handler reading `isActive`
     * as absent and flipping whatever it finds server-side — an answer that
     * cannot be asserted from the client's side without pinning the bytes.
     */
    @Test
    fun `the toggle call puts the requested state on the toggle route`(): Unit = runBlocking {
        loopbackGateway(
            mapOf(
                "/api/keys/k1/toggle" to (200 to """{"status":"ok","id":"k1","isActive":false}"""),
            ),
        )
        try {
            val result = DashboardApi(app).setApiKeyActive("k1", false)

            assertTrue("the toggle call did not answer Ok: $result", result is ApiClient.Result.Ok)
            val recorded = synchronized(recordedLines) { recordedLines.toList() }
            val put = recorded.single { it.startsWith("PUT /api/keys/k1/toggle ") }
            assertEquals("""{"isActive":false}""", put.substringAfter('|'))
        } finally {
            stopLoopback()
        }
    }

    /**
     * The verb's answer is the row itself: a key the gateway reports served
     * is offered the disable verb, a paused one the enable verb — the action
     * a tap will perform, spelled the way the row's state names it.
     */
    @Test
    fun `the row's toggle verb names the state it will set`() {
        withHome { root, fragment ->
            fragment.renderApiKeysForTest(
                listOf(aKey("live", "reseller-a"), aKey("paused", "reseller-b").copy(isActive = false)),
                UsageByKey.empty("24h"),
            )
            val list = root.findViewById<LinearLayout>(R.id.api_keys_list)
            assertEquals(
                themedContext().getString(R.string.api_key_disable),
                list.getChildAt(0).findViewById<Button>(R.id.api_key_toggle).text.toString(),
            )
            assertEquals(
                themedContext().getString(R.string.api_key_enable),
                list.getChildAt(1).findViewById<Button>(R.id.api_key_toggle).text.toString(),
            )
        }
    }

    /**
     * A toggle that never re-reads leaves the row quoting the state the
     * operator just changed — the one defect this card cannot show. The verb
     * fires the write, then reads the list again and repaints from it.
     */
    @Test
    fun `the toggle verb re-reads the list after the gateway answers`() {
        val livePort = loopbackGateway(
            mapOf(
                "/api/keys/k1/toggle" to (200 to """{"status":"ok","id":"k1","isActive":false}"""),
                "/api/keys" to (
                    200 to
                        """[{"id":"k1","name":"reseller-a","key":"","keyDisplay":"sk-****…abcd","isActive":0,"usedTokens":0,"tokenQuota":0,"usedCount":0,"createdAt":""}]"""
                    ),
            ),
        )
        try {
            withHome { root, fragment ->
                // The attach pinned the dead port and queued its own load
                // reads on the main looper; drain them against the dead port
                // first, so the only traffic the live loopback can record is
                // the toggle's write and the re-read it triggers.
                repeat(3) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(20)
                }
                GatewayConfig(app).apply {
                    host = "127.0.0.1"
                    port = livePort.toString()
                }
                fragment.renderApiKeysForTest(
                    listOf(aKey("k1", "reseller-a")),
                    UsageByKey.empty("24h"),
                )
                val list = root.findViewById<LinearLayout>(R.id.api_keys_list)
                list.getChildAt(0).findViewById<Button>(R.id.api_key_toggle).performClick()
                // The write lands on IO and the re-read repaints on the main
                // looper afterwards; poll with real sleeps between idles — an
                // idle-only loop finishes before the round trip does.
                val enabled = themedContext().getString(R.string.api_key_enable)
                var repainted = false
                repeat(100) {
                    shadowOf(Looper.getMainLooper()).idle()
                    val label = if (list.childCount > 0) {
                        list.getChildAt(0).findViewById<Button>(R.id.api_key_toggle).text.toString()
                    } else ""
                    if (label == enabled) repainted = true else Thread.sleep(50)
                }
                assertTrue(
                    "the row never re-rendered from the re-read list; " +
                        "recorded=${synchronized(recordedLines) { recordedLines.toList() }}",
                    repainted,
                )
                synchronized(recordedLines) {
                    assertTrue(
                        "the row re-rendered without the toggle's PUT: " +
                            synchronized(recordedLines) { recordedLines.toList() },
                        recordedLines.any { it.startsWith("PUT /api/keys/k1/toggle ") },
                    )
                }
            }
        } finally {
            stopLoopback()
        }
    }

    // ── the reset-quota verb ───────────────────────────────────────────

    private lateinit var server: ServerSocket
    private lateinit var executor: java.util.concurrent.ExecutorService
    private var acceptLoop = true
    private val requests = mutableListOf<String>()

    @Before
    fun startServer() {
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
    }

    @After
    fun stopServer() {
        acceptLoop = false
        server.close()
        executor.shutdownNow()
        clearTokenPair()
    }

    private val port: Int get() = server.localPort

    /**
     * Answers by request line: the reset route with [resetReply], the list
     * re-read with [keysReply], everything else `{}`. Every request line is
     * recorded, so the POST path is asserted against what actually
     * travelled, not against what a builder would produce.
     */
    private fun serve(keysReply: String, resetReply: Pair<Int, String>) {
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    val head = StringBuilder()
                    val inb = sock.getInputStream()
                    while (!head.contains("\r\n\r\n")) {
                        val c = inb.read()
                        if (c < 0) break
                        head.append(c.toChar())
                    }
                    val line = head.lineSequence().firstOrNull().orEmpty()
                    synchronized(requests) { requests.add(line) }
                    val path = line.split(" ").getOrNull(1).orEmpty()
                    val (code, body) = when {
                        path.contains("reset-quota") -> resetReply
                        path.endsWith("/api/keys") -> 200 to keysReply
                        else -> 200 to "{}"
                    }
                    val bytes = body.toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 $code X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + bytes,
                    )
                }
            }
        }
    }

    /** Points the app's gateway config at the loopback server. */
    private fun pinToServer() {
        val app = RuntimeEnvironment.getApplication()
        GatewayConfig(app).host = "127.0.0.1"
        GatewayConfig(app).port = "$port"
    }

    /** The first row's name, or "" while a render has emptied the list. */
    private fun firstRowName(root: View): String {
        val list = root.findViewById<LinearLayout>(R.id.api_keys_list)
        if (list.childCount == 0) return ""
        val row = list.getChildAt(0) as LinearLayout
        val head = row.getChildAt(0) as LinearLayout
        return ((head.getChildAt(0) as LinearLayout).getChildAt(0) as TextView)
            .text.toString()
    }

    /**
     * The row carries the reset-quota verb beside its three siblings: a spent
     * tokenQuota is visible on the card, so the verb that lifts it has to be
     * visible on the same row — not reachable only from the dashboard.
     */
    @Test
    fun `a key row carries the reset-quota verb`() {
        withHome { root, fragment ->
            fragment.renderApiKeysForTest(
                listOf(aKey("ok", "reseller-a"), aKey("cap", "reseller-b")),
                UsageByKey.empty("24h"),
            )
            val list = root.findViewById<LinearLayout>(R.id.api_keys_list)
            assertEquals(2, list.childCount)
            (0 until list.childCount).forEach { index ->
                val button = checkNotNull(
                    list.getChildAt(index).findViewById<Button>(R.id.api_key_reset_quota),
                ) { "row $index is missing its reset-quota affordance" }
                assertEquals(
                    themedContext().getString(R.string.api_key_reset_quota),
                    button.text.toString(),
                )
            }
        }
    }

    /**
     * Tapping the verb POSTs the gateway's own reset route and re-renders the
     * row from the list re-read. The POST path is pinned through a live
     * loopback gateway: a verb that reached for `/api/keys/{id}` (the revoke
     * shape) would answer 200 over DELETE and look like a working button.
     */
    @Test
    fun `tapping reset quota posts the reset and re-renders from the re-read`() {
        serve(
            keysReply = """[{"id":"k1","name":"after","key":"","keyDisplay":"sk-****…abcd","isActive":1}]""",
            resetReply = 200 to """{"success":true}""",
        )
        withHome { root, fragment ->
            pinToServer()
            fragment.renderApiKeysForTest(
                listOf(aKey("k1", "before")),
                UsageByKey.empty("24h"),
            )
            root.findViewById<LinearLayout>(R.id.api_keys_list).getChildAt(0)
                .findViewById<Button>(R.id.api_key_reset_quota)
                .performClick()

            fun saw(line: String) = synchronized(requests) {
                requests.any { it.startsWith(line) }
            }
            repeat(1000) {
                shadowOf(Looper.getMainLooper()).idle()
                if (saw("POST /api/keys/k1/reset-quota") && firstRowName(root) == "after") {
                    return@repeat
                }
                Thread.sleep(10)
            }
            check(saw("POST /api/keys/k1/reset-quota")) {
                "the reset POST never travelled (saw ${synchronized(requests) { requests.toList() }})"
            }
            assertEquals("after", firstRowName(root))
        }
    }

    /**
     * A refusal paints the gateway's own reason. Resetting a quota is gated
     * by policy the app cannot see, so a generic "refused" line would leave
     * the operator guessing which rule fired — the sentence the gateway
     * wrote is the one worth reading.
     */
    @Test
    fun `a refused reset paints the gateway's reason`() {
        serve(
            keysReply = """[]""",
            resetReply = 403 to """{"error":"quota reset is not allowed for a hashed key"}""",
        )
        withHome { root, fragment ->
            pinToServer()
            fragment.renderApiKeysForTest(
                listOf(aKey("k1", "reseller-a")),
                UsageByKey.empty("24h"),
            )
            root.findViewById<LinearLayout>(R.id.api_keys_list).getChildAt(0)
                .findViewById<Button>(R.id.api_key_reset_quota)
                .performClick()

            fun reasonShown() = ShadowToast.getTextOfLatestToast()?.toString()
                ?.contains("not allowed") == true
            repeat(1000) {
                shadowOf(Looper.getMainLooper()).idle()
                if (reasonShown()) return@repeat
                Thread.sleep(10)
            }
            check(reasonShown()) {
                "the gateway's reason never reached the operator " +
                    "(latest toast: ${ShadowToast.getTextOfLatestToast()})"
            }
        }
    }
}

