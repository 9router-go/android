package go.ninerouter.app

import androidx.appcompat.view.ContextThemeWrapper
import go.ninerouter.app.R
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pins the parsing of the dashboard reads this app reproduces natively:
 * usage by client key, model health and model breakers.
 *
 * The live-quota parsers (`ProviderRef`, `QuotaRow`, `ConnectionLiveUsage`)
 * went with their routes: the methods that called them were deleted first and
 * nothing else reached them. `DeadApiSurfaceTest` now fails on a declared
 * parser whose only callers were tests, so an orphan cannot come back quietly.
 *
 * These are pure JSON→object conversions, and every one of them fails silently:
 * a field named differently in the gateway's response than here parses as 0 or
 * "" and the screen renders an empty panel over a gateway that answered. The
 * fixtures below are the shapes the upstream handlers actually write
 * (`internal/handlers/dashboard/usage*.go`, `models_health.go`,
 * `model_breaker.go`), not an invented convenient one.
 *
 * `/api/model-breakers` is the route that answers. `/api/resilience` is
 * registered upstream but 404s on the shipped gateway, so pinning its shape
 * here would pin a parser against a route that never responds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardUsageApiTest {

    @Test
    fun `usage by key reads rows and the nested totals`() {
        val body = JSONObject(
            """
            {
              "period": "7d",
              "totals": {
                "requests": 12, "errors": 2,
                "promptTokens": 1000, "completionTokens": 500, "cachedTokens": 100,
                "cost": 0.25
              },
              "keys": [
                {
                  "id": "k1", "name": "prod", "key": "sk-…abcd",
                  "keyDisplay": "…abcd", "active": true,
                  "requests": 10, "errors": 1,
                  "promptTokens": 800, "completionTokens": 400, "cachedTokens": 100,
                  "cost": 0.2, "lastUsed": "2026-12-01T10:00:00Z"
                },
                {
                  "id": "", "name": "Deleted key", "key": "sk-…9999",
                  "requests": 2, "errors": 1,
                  "promptTokens": 200, "completionTokens": 100,
                  "cost": 0.05
                }
              ]
            }
            """.trimIndent(),
        )

        val usage = UsageByKey.from(body)

        assertEquals("7d", usage.period)
        assertEquals(2, usage.rows.size)
        assertEquals("prod", usage.rows[0].name)
        assertFalse(usage.rows[0].deleted)
        assertTrue(usage.rows[1].deleted)
        // The nested totals object, not a flat `totals.requests` key.
        assertEquals(12L, usage.totals.requests)
        assertEquals(0.25, usage.totals.cost, 1e-9)
        assertEquals(1500L, usage.totals.tokens)
    }

    @Test
    fun `usage totals compute an error rate over nothing as zero`() {
        val totals = UsageTotals()

        assertEquals(0, totals.errorPercent)
        assertEquals(0, totals.tokens)
    }

    @Test
    fun `usage totals error percent is errors over requests`() {
        val totals = UsageTotals(requests = 40, errors = 10)

        assertEquals(25, totals.errorPercent)
    }

    @Test
    fun `a usage body with no totals parses as zeroes not nulls`() {
        val usage = UsageByKey.from(JSONObject("""{"period":"24h","keys":[]}"""))

        assertEquals(0L, usage.totals.requests)
        assertEquals(0.0, usage.totals.cost, 1e-9)
        assertTrue(usage.rows.isEmpty())
    }

    // ── usage/stats: the summary numbers and the provider breakdown ─

    /**
     * The shape the gateway's `/api/usage/stats` writes: the summary numbers
     * the KPI cards read, the per-provider breakdown, and the recent feed the
     * average latency is derived from — the response carries no top-level
     * average, so the card means the recent rows' latencies (812 and 300).
     */
    private fun usageStatsAnswer(): JSONObject = JSONObject(
        """
        {
          "totalRequests": 1284,
          "totalErrors": 12,
          "totalPromptTokens": 1500000,
          "totalCompletionTokens": 1200000,
          "totalCachedTokens": 1100000,
          "successRate": 99.1,
          "totalCost": 12.3456,
          "errorProvider": "glm",
          "byProvider": {
            "claude": {"requests": 900, "promptTokens": 1300000,
                       "completionTokens": 900000, "cachedTokens": 700000,
                       "cost": 9.87},
            "glm": {"requests": 384, "promptTokens": 200000,
                    "completionTokens": 300000, "cachedTokens": 400000,
                    "cost": 2.4756}
          },
          "byModel": {
            "claude-opus-4": {"requests": 900, "promptTokens": 1300000,
                              "completionTokens": 900000, "cachedTokens": 700000,
                              "cost": 9.87},
            "glm-4": {"requests": 384, "promptTokens": 200000,
                      "completionTokens": 300000, "cachedTokens": 400000,
                      "cost": 2.4756}
          },
          "recentRequests": [
            {"timestamp": "2026-12-05T02:00:00Z", "model": "claude-opus-4",
             "provider": "claude", "status": "success", "latencyMs": 812},
            {"timestamp": "2026-12-05T02:05:00Z", "model": "glm-4",
             "provider": "glm", "status": "error", "latencyMs": 300}
          ]
        }
        """
    )

    @Test
    fun `usage stats reads the summary totals`() {
        val stats = UsageStats.from(usageStatsAnswer())

        assertEquals(1284L, stats.totalRequests)
        assertEquals(12L, stats.errorCount)
        // prompt + completion only: the gateway already folds cached into
        // prompt, so adding it again double counts cache-heavy traffic.
        assertEquals(2_700_000L, stats.totalTokens)
        // The response carries no top-level average; it is the mean of the
        // recent feed's recorded latencies (812 and 300).
        assertEquals(556L, stats.avgLatencyMs)
    }

    @Test
    fun `usage stats with no recent feed reports no latency`() {
        val stats = UsageStats.from(JSONObject("""{"totalRequests":5,"totalErrors":0}"""))

        assertEquals(5L, stats.totalRequests)
        // A latency of zero means "nothing to average", not "requests took no
        // time" - the card draws a dash for it.
        assertEquals(0L, stats.avgLatencyMs)
    }

    @Test
    fun `usage details reads the success rate cost and the provider breakdown`() {
        val details = UsageDetails.from(usageStatsAnswer())

        assertEquals(99.1, details.successRate!!, 1e-9)
        assertEquals(12.3456, details.totalCost, 1e-9)
        assertEquals("glm", details.errorProvider)
        // One bucket per provider the gateway reported, sorted by requests.
        assertEquals(listOf("claude", "glm"), details.byProvider.map { it.name })
        val claude = details.byProvider[0]
        assertEquals(900L, claude.requests)
        assertEquals(2_200_000L, claude.tokens)
        assertEquals(9.87, claude.cost, 1e-9)
        // The per-model breakdown travels beside the provider one: the read
        // asks for the view that builds it (`views=model`), and an unknown
        // view name is ignored upstream, so a spelling the gateway does not
        // define answers with `byModel` empty no matter what the payload
        // holds. The URL that asks for it is pinned below.
        assertEquals(listOf("claude-opus-4", "glm-4"), details.byModel.map { it.name })
        assertEquals(900L, details.byModel[0].requests)
        assertEquals(2_200_000L, details.byModel[0].tokens)
    }

    @Test
    fun `usage stats asks the gateway for a view it defines`() {
        // `parseUsageStatsViews` (internal/handlers/usage_stats.go) knows
        // none/model/account/apiKey/endpoint and silently ignores every other
        // name, so an invented spelling — the `full` this URL used to carry —
        // builds only byProvider and drops every per-model row the screen is
        // offered. Pin that the views value is one the gateway answers.
        val views = Regex("[?&]views=([^&]*)")
            .find(DashboardApi.usageStatsUrl("24h"))
            ?.groupValues?.get(1)
        assertTrue(
            "views must name a breakdown the gateway defines, was $views",
            views in setOf("none", "model", "account", "apiKey", "endpoint"),
        )
        // The period still rides along, URL-encoded the way every other
        // perioded read builds it.
        assertEquals(
            "/api/usage/stats?period=24h&views=model",
            DashboardApi.usageStatsUrl("24h"),
        )
        assertEquals(
            "/api/usage/stats?period=7d&views=model",
            DashboardApi.usageStatsUrl("7d"),
        )
    }

    @Test
    fun `usage details with an empty body parses as zeroes not nulls`() {
        val details = UsageDetails.from(JSONObject("{}"))

        assertEquals(0L, details.stats.totalRequests)
        assertEquals(0.0, details.totalCost, 1e-9)
        // A gateway with no traffic answers exactly this, so a null here is a
        // card that crashes rather than one that says "no usage".
        assertNull(details.successRate)
        assertTrue(details.byProvider.isEmpty())
        assertTrue(details.recentRequests.isEmpty())
    }

    // ── models/health ───────────────────────────────────────────────────

    @Test
    fun `model health reads config audit and failure counters`() {
        val body = JSONObject(
            """
            {
              "config": {"enabled": true, "threshold": 3, "cooldownMs": 600000},
              "audit": [
                {"action":"disable","provider":"glm","model":"glm-5","reason":"3 consecutive failures","at":"2026-12-01T09:00:00Z"}
              ],
              "failures": {
                "glm/glm-5": 2,
                "claude/claude-opus": {"consecutiveFailures": 1}
              }
            }
            """.trimIndent(),
        )

        val health = ModelHealth.from(body)

        assertTrue(health.enabled)
        assertEquals(1, health.audit.size)
        assertEquals("disable", health.audit[0].action)
        assertEquals("glm-5", health.audit[0].model)
        // The counter arrives either bare or wrapped; both are the number.
        assertEquals(2, health.failures["glm/glm-5"])
        assertEquals(1, health.failures["claude/claude-opus"])
    }

    @Test
    fun `model health with nothing wired reads empty rather than null`() {
        val health = ModelHealth.from(JSONObject("{}"))

        assertFalse(health.enabled)
        assertTrue(health.audit.isEmpty())
        assertTrue(health.failures.isEmpty())
    }

    @Test
    fun `model health failure counters read either the bare count or a count object`() {
        val body = JSONObject(
            """
            {
              "config": {"enabled": true},
              "failures": {
                "glm/glm-5": 2,
                "claude/claude-opus": {"count": 1}
              }
            }
            """.trimIndent(),
        )

        val health = ModelHealth.from(body)

        assertEquals(2, health.failures["glm/glm-5"])
        // `count` is the gateway's other spelling of the same counter; a
        // screen showing "2 of 3 failures" reads it either way.
        assertEquals(1, health.failures["claude/claude-opus"])
    }

    @Test
    fun `an audit entry reads its time from the timestamp field`() {
        val body = JSONObject(
            """
            {
              "config": {"enabled": true},
              "audit": [
                {"action":"probe","provider":"glm","model":"glm-5","reason":"healthy","timestamp":"2026-12-02T08:30:00Z"}
              ]
            }
            """.trimIndent(),
        )

        val entry = ModelHealth.from(body).audit.single()

        assertEquals("2026-12-02T08:30:00Z", entry.at)
    }

    // ── model breakers ───────────────────────────────────────────────────

    /**
     * The route is `/api/model-breakers`, and the shape is a `models` array of
     * provider/model pairs - NOT `/api/resilience`'s `breakers`/`semaphore`.
     * Upstream registers `/api/resilience` too, but the shipped gateway answers
     * it with 404; the parsers here are pinned to the route that actually
     * answers.
     */
    @Test
    fun `model breakers read the provider model pairs`() {
        val body = JSONObject(
            """
            {
              "models": [
                {"provider":"claude","model":"claude-opus-4","state":"cooling","failures":2,"cooldowns":1,"retryAfterMs":4200},
                {"provider":"glm","model":"glm-5","state":"disabled","failures":3,"cooldowns":2,"retryAfterMs":0},
                {"provider":"openai","model":"gpt-5","state":"closed","failures":0,"cooldowns":0,"retryAfterMs":0}
              ]
            }
            """.trimIndent(),
        )

        val rows = ModelBreakerRow.listFrom(body.optJSONArray("models"))

        assertEquals(3, rows.size)
        // The gateway sorts cooling/disabled first; that order is kept.
        assertEquals("claude/claude-opus-4", rows[0].label)
        assertEquals("glm/glm-5", rows[1].label)

        val cooling = rows[0]
        assertTrue(cooling.isBlocking)
        assertEquals(2, cooling.failures)
        // Rounded up: 4200ms is 5s of waiting, not 4.
        assertEquals(5L, cooling.retryAfterSeconds)

        // A disabled row blocks too, but has no timer - it does not return on
        // its own, so a 0 here must not read as "5 seconds away".
        val disabled = rows[1]
        assertTrue(disabled.isBlocking)
        assertEquals(0L, disabled.retryAfterSeconds)

        assertFalse(rows[2].isBlocking)
    }

    @Test
    fun `a model breaker row with no state does not block`() {
        val rows = ModelBreakerRow.listFrom(
            JSONObject("""{"models":[{"provider":"p","model":"m"}]}""").optJSONArray("models"),
        )

        assertFalse(rows[0].isBlocking)
        assertEquals(0L, rows[0].retryAfterSeconds)
    }

    @Test
    fun `a model breaker with only a model name labels by the model`() {
        val rows = ModelBreakerRow.listFrom(
            JSONObject("""{"models":[{"model":"gpt-5"}]}""").optJSONArray("models"),
        )

        assertEquals("gpt-5", rows[0].label)
    }

    @Test
    fun `an empty models array reads empty`() {
        // The gateway's real answer today: {"models":[]}.
        val rows = ModelBreakerRow.listFrom(JSONObject("""{"models":[]}""").optJSONArray("models"))

        assertTrue(rows.isEmpty())
    }

    @Test
    fun `a body with no models key reads empty`() {
        val rows = ModelBreakerRow.listFrom(JSONObject("{}").optJSONArray("models"))

        assertTrue(rows.isEmpty())
    }


    // ── request details: the read this app makes for the Details card ────

    /**
     * The request-details read encodes its period the way every sibling does.
     *
     * `compressionUrl` and `usageStatsUrl` route the period through
     * [DashboardApi.urlEnc]; this one interpolated it raw, so a label
     * carrying `&` reached the gateway as a shorter period plus a query
     * parameter nobody asked for — the window silently narrowed to the
     * text before the `&`. A `+` survives the transport as itself, which a
     * query parser reads back as a space, so that label narrowed too. The
     * request lines are read off a loopback socket because it is the only
     * place the defect is observable: OkHttp percent-encodes a space on
     * its way out, so a URL-string assertion alone would pass on the
     * broken code for a period with a space.
     */
    @Test
    fun `request details percent-encodes its period`() = runBlocking {
        val seen = ConcurrentLinkedQueue<String>()
        val pool = Executors.newSingleThreadExecutor()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        pool.execute {
            while (true) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    val requestLine = reader.readLine() ?: ""
                    seen.add(requestLine)
                    while (true) if (reader.readLine().isNullOrEmpty()) break
                    val bytes = "{\"requests\":[]}".toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 200 X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + bytes,
                    )
                }
            }
        }
        val app: android.content.Context = RuntimeEnvironment.getApplication()
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
        try {
            // Both labels ride the same read the Details card makes; the
            // second is the one the raw interpolation breaks on, because
            // the transport keeps `&` and `+` exactly as written.
            DashboardApi(themedContext()).usageRequestDetailsRead(period = "24 h")
            DashboardApi(themedContext()).usageRequestDetailsRead(period = "7d&x=1")
        } finally {
            GatewayConfig(app).apply {
                host = GatewayConfig.DEFAULT_HOST
                port = GatewayConfig.DEFAULT_PORT.toString()
            }
            server.close()
            pool.shutdownNow()
        }

        val deadline = System.currentTimeMillis() + 5_000
        while (seen.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(5)
        val lines = seen.toList()
        assertEquals("both reads must reach the gateway: $lines", 2, lines.size)
        assertEquals(
            "GET /api/usage/request-details?period=24%20h&limit=20&offset=0 HTTP/1.1",
            lines[0],
        )
        assertEquals(
            "GET /api/usage/request-details?period=7d%26x%3D1&limit=20&offset=0 HTTP/1.1",
            lines[1],
        )
    }

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    // ── helpers ─────────────────────────────────────────────────────────

    @Test
    fun `urlEnc percent-encodes a space rather than plus`() {
        // The gateway reads a period label, so this is inert today; the test
        // pins it so a future value that does carry a space cannot decode back.
        assertEquals("24h", DashboardApi.urlEnc("24h"))
        assertEquals("30d", DashboardApi.urlEnc("30d"))
        assertEquals("a%20b", DashboardApi.urlEnc("a b"))
    }
}