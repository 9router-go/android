package go.ninerouter.app

import android.content.Context
import android.os.Looper
import android.view.LayoutInflater
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Pins the parsing of the plans list, the request-details rows and the
 * per-client-key spend — the three
 * gateway reads whose wire shapes this app previously had wrong.
 *
 * All fail silently: a field named differently in the gateway's response than
 * here parses as 0 or "" and whatever screen consumes the result renders an
 * empty table over a gateway that answered. The fixtures are the shapes the
 * upstream handlers write (`internal/handlers/dashboard/plans.go`,
 * `internal/handlers/usage_stats.go`,
 * `internal/handlers/dashboard/usage_by_api_key.go`), not an invented
 * convenient one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardContractTest {

    /**
     * `GET /api/proxy-pools` answers the `{"proxyPools":[…]}` envelope and adds
     * `boundConnectionCount` per row when the request carries
     * `includeUsage=true` (proxypools.go: the counts are written only under
     * that flag). Without the flag every row parses 0 bound, which is the one
     * number that decides whether a pool is load-bearing — so the client sends
     * it unconditionally and this pins both halves of the contract.
     */
    @Test
    fun `proxy pools read from the envelope with the bound counts`() {
        val payload = JSONObject(
            """
            {
              "proxyPools": [
                {"id": "p1", "name": "homeres", "type": "http",
                 "proxyUrl": "http://127.0.0.1:1080", "isActive": true,
                 "testStatus": "ok", "latency": 42,
                 "boundConnectionCount": 3},
                {"id": "p2", "name": "backup", "type": "socks5",
                 "proxyUrl": "socks5://127.0.0.1:1081", "isActive": false,
                 "boundConnectionCount": 0}
              ]
            }
            """.trimIndent(),
        )

        val pools = ProxyPool.listFrom(payload.optJSONArray("proxyPools") ?: error("no pools array"))

        assertEquals(2, pools.size)
        assertEquals("homeres", pools[0].name)
        assertEquals("http", pools[0].type)
        assertTrue(pools[0].isActive)
        assertEquals(3, pools[0].boundConnectionCount)
        // A pool the request did not ask usage for answers without the field:
        // it reads 0, which is why the client sends includeUsage=true.
        assertEquals(0, pools[1].boundConnectionCount)
        assertFalse(pools[1].isActive)
    }

    /**
     * `GET /api/plans` answers `{"plans":[…]}`, not a bare array
     * (plans.go `HandleListPlans`). Reading it as an array threw and left the
     * list empty on a gateway that always carries the default plan, which made
     * a create look like it did nothing.
     */
    @Test
    fun `plans read from the envelope with the gateway field names`() {
        val payload = JSONObject(
            """
            {
              "plans": [
                {
                  "id": "default", "name": "Default",
                  "limitTokens": 200000, "rpmLimit": 60,
                  "tpmLimit": 100000, "period": "monthly",
                  "allowedModels": []
                }
              ]
            }
            """.trimIndent(),
        )

        val plans = PlanEntry.listFrom(payload.optJSONArray("plans") ?: error("no plans array"))

        assertEquals(1, plans.size)
        assertEquals("default", plans[0].id)
        assertEquals(200_000L, plans[0].limitTokens)
        assertEquals(60, plans[0].rpmLimit)
    }

    /**
     * Every row of the envelope maps, not only the first.
     *
     * [PlanEntry.listFrom] walks the array, and a screen that renders a list
     * off a one-row parse loses every plan after the first while still looking
     * correct for a gateway with only the default plan - which is what the
     * test above pins.
     */
    @Test
    fun `plans list maps every row of the envelope`() {
        val payload = JSONObject(
            """
            {
              "plans": [
                {
                  "id": "default", "name": "Default",
                  "limitTokens": 200000, "rpmLimit": 60,
                  "tpmLimit": 100000, "period": "monthly",
                  "allowedModels": []
                },
                {
                  "id": "pro", "name": "Pro",
                  "limitTokens": 1000000, "rpmLimit": 600,
                  "tpmLimit": 400000, "period": "monthly",
                  "allowedModels": ["claude-sonnet-4"]
                }
              ]
            }
            """.trimIndent(),
        )

        val plans = PlanEntry.listFrom(payload.optJSONArray("plans") ?: error("no plans array"))

        assertEquals(listOf("default", "pro"), plans.map { it.id })
        assertEquals(1_000_000L, plans[1].limitTokens)
        assertEquals(600, plans[1].rpmLimit)
    }

    /**
     * One request-details row nests its latency in `latency.{ttft,total}` and
     * its token counts in `tokens.*` (`detailListItem`), and its loop warning
     * is text. The flat-field parser read 0 ms and 0 tokens off a row the
     * gateway had fully populated.
     */
    @Test
    fun `request detail row reads the nested latency and tokens`() {
        val row = RequestDetailRow.from(
            JSONObject(
                """
                {
                  "id": "req-1",
                  "timestamp": "2026-12-03T12:00:00Z",
                  "provider": "claude",
                  "model": "claude-sonnet-4",
                  "status": "success",
                  "latency": {"ttft": 320, "total": 4820},
                  "tokens": {"promptTokens": 1200, "completionTokens": 300, "savedTokens": 40},
                  "cost": 0.0123,
                  "loopWarning": "repeated tool call"
                }
                """.trimIndent(),
            ),
        )

        assertEquals("req-1", row.id)
        assertEquals(4820L, row.durationMs)
        assertEquals(320L, row.ttftMs)
        assertEquals(1200L, row.promptTokens)
        assertEquals(300L, row.completionTokens)
        assertEquals(40L, row.savedTokens)
        assertTrue(row.loopWarning)
    }

    /**
     * The gateway writes the token counts snake_case, off the stored
     * `TokensJSON` the collapsed row carries verbatim (`detailListItem`,
     * `internal/handlers/usage_stats.go`): `prompt_tokens`, `completion_tokens`,
     * `saved_tokens`, with `input_tokens`/`output_tokens` as the Anthropic
     * spellings. Reading the camelCase names parsed every live row as zero
     * tokens, so the saved-token badge this row exists for never appeared on a
     * gateway that had answered in full.
     */
    @Test
    fun `request detail row reads the gateway's snake_case token counts`() {
        val row = RequestDetailRow.from(
            JSONObject(
                """
                {
                  "id": "req-7",
                  "provider": "openai",
                  "model": "gpt-5.5",
                  "status": "success",
                  "latency": {"ttft": 120, "total": 900},
                  "tokens": {
                    "prompt_tokens": 1000,
                    "completion_tokens": 200,
                    "cached_tokens": 64,
                    "saved_tokens": 320
                  },
                  "cost": 0.42
                }
                """.trimIndent(),
            ),
        )

        assertEquals(1000L, row.promptTokens)
        assertEquals(200L, row.completionTokens)
        assertEquals(320L, row.savedTokens)
        assertEquals(900L, row.durationMs)
        assertEquals(120L, row.ttftMs)
    }

    /**
     * The envelope `HandleRequestDetails` writes is `{details, total, limit,
     * offset}`: the array key the parser's second branch reads, the total the
     * header shows, and the offset the page starts at. A next page is the
     * arithmetic of those three, and it is what tells a card that the window
     * holds more than the page in front of the operator.
     */
    @Test
    fun `request details page reads the pagination envelope`() {
        val page = RequestDetailsPage.from(
            JSONObject(
                """
                {
                  "details": [
                    {"id": "req-1", "model": "claude-sonnet-4"},
                    {"id": "req-2", "model": "gpt-5.5"}
                  ],
                  "total": 37,
                  "limit": 20,
                  "offset": 0
                }
                """.trimIndent(),
            ),
        )

        assertEquals(listOf("req-1", "req-2"), page.rows.map { it.id })
        assertEquals(37, page.total)
        assertEquals(0, page.offset)
        assertTrue(page.hasMore)
    }

    /** The last page is the one where the offset and the rows reach the total. */
    @Test
    fun `a page that reaches the total has no next page`() {
        val page = RequestDetailsPage.from(
            JSONObject(
                """
                {
                  "details": [
                    {"id": "req-36", "model": "claude-sonnet-4"},
                    {"id": "req-37", "model": "gpt-5.5"}
                  ],
                  "total": 37,
                  "limit": 20,
                  "offset": 35
                }
                """.trimIndent(),
            ),
        )

        assertEquals(35, page.offset)
        assertFalse(page.hasMore)
    }

    /**
     * `GET /api/usage/request-details/{id}` answers the stored payload wrapped
     * in a `detail` key (`HandleRequestDetail`), and the sheet the list opens
     * reads exactly that inner object. Reading the outer body instead parsed
     * every field as absent, which drew an empty sheet over a request the
     * gateway had answered in full.
     */
    @Test
    fun `the request detail body unwraps the detail key`() {
        val body = JSONObject(
            """
            {
              "detail": {
                "id": "req-1",
                "requestedModel": "claude-sonnet-4-20250514",
                "provider": "claude",
                "tokens": {"prompt_tokens": 1200, "saved_tokens": 40}
              }
            }
            """.trimIndent(),
        )

        val detail = body.requestDetailBody()

        assertEquals("req-1", detail?.optString("id"))
        assertEquals("claude-sonnet-4-20250514", detail?.optString("requestedModel"))
        // The unwrapped body parses through the same row parser the list uses.
        assertEquals(40L, RequestDetailRow.from(detail!!).savedTokens)
    }

    /**
     * `GET /api/vault/status` answers `{enabled, sealedCount, plaintextCount}` —
     * the gateway's own map in `HandleGetVaultStatus`
     * (`internal/handlers/dashboard/vault.go`). The flag says sealing is armed,
     * the counts say how many credential slots are on each side of the
     * migration, and the dashboard's Security panel renders exactly these three.
     *
     * A field read under a different name parses as 0/false, which would draw an
     * "Unlocked (plaintext)" row over a vault that had just sealed every slot —
     * the same silent-empty failure the plans and request-details fixtures above
     * guard against, on the one route whose wrong answer understates what
     * protects the operator's credentials.
     */
    @Test
    fun `vault status reads the gateway field names`() {
        val status = VaultStatus.from(
            JSONObject(
                """
                {
                  "enabled": true,
                  "sealedCount": 12,
                  "plaintextCount": 3
                }
                """.trimIndent(),
            ),
        )

        assertTrue(status.enabled)
        assertEquals(12, status.sealedCount)
        assertEquals(3, status.plaintextCount)
        // The plaintext count above zero is the "a rotate is still owed" signal,
        // so health is not "armed" alone.
        assertFalse(status.allSealed)
    }

    /** An armed vault with nothing left plaintext is the healthy end state. */
    @Test
    fun `vault status with no plaintext slot left is all sealed`() {
        val status = VaultStatus.from(
            JSONObject("""{"enabled": true, "sealedCount": 8, "plaintextCount": 0}"""),
        )
        assertTrue(status.allSealed)
    }

    /**
     * A body the gateway stripped to nothing parses as an unarmed vault with no
     * slots, not as a crash: `opt*` defaults are the "route answered, carried
     * nothing" state, and a crash here would take the configuration card down
     * with it.
     */
    @Test
    fun `an empty vault status body parses as unarmed with no slots`() {
        val status = VaultStatus.from(JSONObject("{}"))
        assertFalse(status.enabled)
        assertEquals(0, status.sealedCount)
        assertEquals(0, status.plaintextCount)
        assertFalse(status.allSealed)
    }

/** A row with none of the optional blocks still parses to the empty row. */
@Test
fun `request detail row without latency or tokens stays zero and silent`() {
    val row = RequestDetailRow.from(JSONObject("""{"id":"req-2","status":"error"}"""))

        assertEquals("req-2", row.id)
        assertEquals(0L, row.durationMs)
        assertEquals(null, row.ttftMs)
        assertFalse(row.loopWarning)
    }

    /**
     * The combos list is a bare array, and each row carries its models as a
     * JSON *string* — `models.Combo.Models` is a string column, so
     * `HandleGetCombos` writes `"models": "[\"a\",\"b\"]"`. Reading the field
     * as an array returned null and every combo rendered as 0 models on a
     * gateway that had answered in full.
     */
    @Test
    fun `combo row reads the model list the gateway stores as a string`() {
        val combos = ComboEntry.listFrom(
            JSONArray(
                """
                [
                  {
                    "id": "cmb-1",
                    "name": "coding",
                    "kind": "combo",
                    "models": "[\"claude/sonnet\",\"gpt/4o\"]",
                    "strategy": "fallback",
                    "matchRules": "",
                    "autoMembers": []
                  }
                ]
                """.trimIndent(),
            ),
        )

        assertEquals(1, combos.size)
        assertEquals("cmb-1", combos[0].id)
        assertEquals("coding", combos[0].name)
        assertEquals("fallback", combos[0].strategy)
        assertEquals(2, combos[0].modelCount)
    }

    /**
     * A plain array still counts — the create endpoint normalises either
     * shape, so a row that arrives one way or the other must read the same.
     */
    @Test
    fun `combo row also reads a model list that arrives as an array`() {
        val combo = ComboEntry.from(
            JSONObject(
                """
                {"id":"cmb-2","name":"cheap","models":["gpt/mini"],"strategy":"round-robin"}
                """.trimIndent(),
            ),
        )

        assertEquals(1, combo.modelCount)
        assertEquals("round-robin", combo.strategy)
    }

    /** A missing or unreadable model list counts zero; the row survives. */
    @Test
    fun `combo row without a model list stays at zero models`() {
        assertEquals(0, ComboEntry.from(JSONObject("""{"id":"cmb-3","name":"empty"}""")).modelCount)
        assertEquals(0, ComboEntry.from(JSONObject("""{"id":"cmb-4","models":"not json"}""")).modelCount)
    }

    /**
     * `GET /api/usage/api-keys` answers `{period, keys:[…], totals}`, the body
     * `usageBy_api_key.go`'s `UsageByAPIKeyResponse` writes. Two traps live in
     * that shape, and the parser that had them wrong served the Usage page's
     * key panel. The row's `active` is a JSON boolean here, but a gateway that
     * answers 1 for true is real (`opt` with both types); and a key deleted
     * after it spent arrives named "Deleted key" — the spend is real and the
     * row stays, which is why `deleted` is a parsed field and not a filter.
     */
    @Test
    fun `per client key spend parses the envelope the usage route writes`() {
        val payload = JSONObject(
            """
            {
              "period": "24h",
              "keys": [
                {
                  "id": "k1", "name": "reseller-a", "key": "sk-****abcd",
                  "keyDisplay": "sk-****…abcd", "active": true,
                  "requests": 12, "errors": 1,
                  "promptTokens": 1000, "completionTokens": 500,
                  "cachedTokens": 2500, "cost": 0.0421,
                  "lastUsed": "2026-12-05T10:00:00Z"
                },
                {
                  "id": "k9", "name": "Deleted key", "key": "sk-****wxyz",
                  "keyDisplay": "sk-****…wxyz", "active": 0,
                  "requests": 3, "errors": 3,
                  "promptTokens": 10, "completionTokens": 0,
                  "cachedTokens": 0, "cost": 0.0
                }
              ],
              "totals": {
                "requests": 15, "errors": 4,
                "promptTokens": 1010, "completionTokens": 500,
                "cachedTokens": 2500, "cost": 0.0421
              }
            }
            """.trimIndent(),
        )

        val spend = UsageByKey.from(payload)

        assertEquals("24h", spend.period)
        assertEquals(2, spend.rows.size)
        // The masked key on the API keys page's own form survives: a parser
        // reading only `key` drops the mask the dashboard shows.
        assertEquals("sk-****…abcd", spend.rows[0].keyDisplay)
        // A 1 for true is a real gateway answer, not a bug to crash on.
        assertFalse(spend.rows[1].active)
        // The deleted key's row stays — spend that no live key holds is still
        // money spent, and dropping it under-counts the panel.
        assertTrue(spend.rows[1].deleted)
        assertEquals(1L, spend.rows[0].totals.errors)
        assertEquals(12L, spend.rows[0].totals.requests)
        // Totals come from the nested object: a flat read of `totals.*` parses
        // as 0 and the panel's summary reads empty over a full list.
        assertEquals(15L, spend.totals.requests)
        assertEquals(0.0421, spend.totals.cost, 1e-9)
    }

    /**
     * The same envelope on a gateway that predates the route is a 404 the API
     * turns into `UsageByKey.empty(period)`: no rows, zero totals. Whatever
     * renders it must be able to draw that, and this is the proof — an empty
     * spend lists no rows rather than throwing.
     */
    @Test
    fun `missing usage route reads as empty`() {
        val spend = UsageByKey.empty("24h")

        assertEquals("24h", spend.period)
        assertTrue(spend.rows.isEmpty())
        assertEquals(0L, spend.totals.requests)
        assertEquals(0.0, spend.totals.cost, 1e-9)
    }

    // ------------------------------------------------------- the login gate

    /** The tunnel client the test drives: no connector, nothing live. */
    private class FakeTunnelApi(context: Context) : TunnelApiClient(context) {
        override suspend fun status(): TunnelStatus = TunnelStatus()

        override suspend fun tailscaleCheck(): TailscaleState =
            TailscaleState(installed = false, loggedIn = false, tunnelUrl = "", reachable = false)
    }

    private lateinit var app: Context
    private lateinit var server: ServerSocket
    private lateinit var executor: ExecutorService
    private var acceptLoop = true
    private val requestLines: MutableList<String> = mutableListOf()
    private val CRLF = charArrayOf(13.toChar(), 10.toChar()).concatToString()

    @Before
    fun startGateServer() {
        app = RuntimeEnvironment.getApplication()
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
        requestLines.clear()
    }

    @After
    fun stopGateServer() {
        acceptLoop = false
        server.close()
        executor.shutdownNow()
        // The prefs are shared with every other test class in this JVM.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    /**
     * Answers each accepted connection with the body its request line names.
     *
     * One body per exact path: the gateway's public login-gate route and the
     * auth-gated settings row are two different requests, and the assertion
     * that matters is which one the card asks. [requestLines] records every
     * request line, which is what proves the public route is read at all.
     */
    private fun serve(routes: Map<String, String>) {
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    val requestLine = reader.readLine() ?: ""
                    while (true) if (reader.readLine().isNullOrEmpty()) break
                    synchronized(requestLines) { requestLines.add(requestLine) }
                    val path = requestLine.split(" ").getOrElse(1) { "" }
                    val bytes = (routes[path] ?: "{}").toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 200 OK" + CRLF +
                            "Content-Type: application/json" + CRLF +
                            "Content-Length: ${bytes.size}" + CRLF +
                            "Connection: close" + CRLF + CRLF).toByteArray() + bytes,
                    )
                }
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
    }

    /**
     * The tunnel card asks the gateway's own public route for the login
     * gate, instead of fetching the whole settings row for one flag.
     *
     * `GET /api/settings/require-login` is mounted outside the auth group
     * (`internal/handlers/router.go`: `status/login/logout/require-login`
     * are public so they answer before any session exists). The card used
     * to read `GET /api/settings` — a 60-field row behind auth — and pick a
     * password warning off it, which is a whole-row fetch for one flag and
     * a second route this card had no business knowing. The fixture is the
     * shape the handler writes (`internal/handlers/dashboard/auth.go`:
     * `HandleRequireLogin`); a gateway whose login switch is off refuses to
     * activate a tunnel at all, so the card's line names that instead.
     */
    @Test
    fun `the tunnel card reads its login gate from the gateway's own route`() {
        serve(
            mapOf(
                "/api/settings/require-login" to
                    """{"requireLogin":false,"tunnelDashboardAccess":false,"requestIsLocal":true}""",
                "/api/settings" to """{"hasPassword":true,"requireLogin":true}""",
            ),
        )
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val host = controller.get()
        val root = LayoutInflater.from(ContextThemeWrapper(host, R.style.AppTheme))
            .inflate(R.layout.view_reachability, null)
        val section = ReachabilitySection(
            host = host,
            scope = CoroutineScope(Dispatchers.Main.immediate),
            root = root,
            api = FakeTunnelApi(host),
        )
        section.attach()
        section.refresh(autoStart = false)
        val warning = root.findViewById<TextView>(R.id.tunnel_local_only_warning)
        // The gate read crosses threads — ApiClient runs on IO — so the
        // repaint lands on the main looper after refresh returns. Poll with
        // real time between idles: a rapid idle-only loop outruns the round
        // trip on a loaded box, and the bound still fails a read that never
        // lands rather than passing by luck.
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idle()
            if (warning.text == host.getString(R.string.tunnel_local_only_login_off)) return@repeat
            Thread.sleep(50)
        }

        synchronized(requestLines) {
            assertTrue(
                "the gateway's login-gate route is never called: $requestLines",
                requestLines.any { it.contains("/api/settings/require-login") },
            )
        }
        assertNotEquals(
            "the card must not answer the login question from the settings row: ${warning.text}",
            host.getString(R.string.tunnel_local_only_secured),
            warning.text.toString(),
        )
        assertEquals(
            "the card must name the gate the gateway's own answer gives: ${warning.text}",
            host.getString(R.string.tunnel_local_only_login_off),
            warning.text.toString(),
        )
        controller.pause().stop().destroy()
    }

    /**
     * The login sentence is not matched out of an error body.
     *
     * `TunnelStatus.friendlyError` used to read a 401 body's text ("401",
     * "session required") and answer "the gateway needs a dashboard login"
     * from it. That is a guess with the wrong fix half the time: a native
     * call answers 401 for a stale CLI token just as it does for a login
     * gate, and naming a login screen sends the operator to a password
     * prompt when the fix is the data-directory setting. The gateway
     * answers the question itself on the public route the card reads, so
     * the error line keeps the gateway's own words.
     */
    @Test
    fun `a login gate is not matched out of the error body`() {
        val gatewayWords = """HTTP 401: {"error":"invalid_api_key"}"""
        assertEquals(
            gatewayWords,
            TunnelStatus(error = gatewayWords).friendlyError,
        )
    }
}
