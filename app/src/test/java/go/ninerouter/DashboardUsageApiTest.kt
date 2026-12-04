package go.ninerouter.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the parsing of the dashboard reads this app reproduces natively:
 * usage by client key, a provider's live quotas, model health and model
 * breakers.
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

    // ── usage/{providers,api-keys} ──────────────────────────────────────

    @Test
    fun `provider refs read id and name`() {
        val body = JSONObject(
            """{"providers":[{"id":"claude","name":"claude"},{"id":"glm","name":"glm"}]}""",
        )

        val refs = ProviderRef.listFrom(body.optJSONArray("providers"))

        assertEquals(listOf("claude", "glm"), refs.map { it.id })
        assertEquals(listOf("claude", "glm"), refs.map { it.name })
    }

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

    // ── usage/{connectionId}: live quotas ───────────────────────────────

    @Test
    fun `live usage reads the named quota rows and its plan`() {
        val body = JSONObject(
            """
            {
              "plan": "claude-pro",
              "quotas": {
                "session (5h)": {"used": 120, "total": 500, "remainingPercentage": 76},
                "weekly": {"unlimited": true}
              }
            }
            """.trimIndent(),
        )

        val live = ConnectionLiveUsage.from(body)

        assertEquals("claude-pro", live.plan)
        assertTrue(live.hasQuotas)
        assertEquals(2, live.quotas.size)
        val session = live.quotas.first { it.name == "session (5h)" }
        assertEquals(76, session.remainingPercent)
        assertEquals(24, session.usedPercent)
    }

    @Test
    fun `live usage with only a message explains instead of listing quotas`() {
        // The web hides the quota table whenever a message is set; this class
        // keeps the message so a screen can show the same explanation.
        val body = JSONObject("""{"message":"quota API rejected the current token"}""")

        val live = ConnectionLiveUsage.from(body)

        assertEquals("quota API rejected the current token", live.message)
        assertFalse(live.hasQuotas)
        assertTrue(live.quotas.isEmpty())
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


    // ── plans and request-detail rows ───────────────────────────────────

    /**
     * `GET /api/plans` answers `{"plans":[…]}`, and the plan fields are the
     * gateway's own spelling (`internal/handlers/dashboard/plans.go`
     * `planResponse`): `limitTokens`, `rpmLimit`, `tpmLimit`, `period`,
     * `allowedModels`. Reading the app's invented names parsed 0 on every
     * field, so a plan rendered empty over a gateway that answered in full.
     */
    @Test
    fun `plans read from the envelope with the gateway field names`() {
        val payload = JSONObject(
            """
            {
              "plans": [
                {
                  "id": "default", "name": "Default",
                  "limitTokens": 200000, "rpmLimit": 60, "tpmLimit": 100000,
                  "period": "monthly", "allowedModels": [], "hardCutoff": true
                },
                {
                  "id": "combo", "name": "Combo",
                  "limitTokens": 500000, "rpmLimit": 120, "tpmLimit": 300000,
                  "period": "daily",
                  "allowedModels": ["claude-sonnet-4", "gpt-5"],
                  "hardCutoff": false
                }
              ]
            }
            """.trimIndent(),
        )

        val plans = PlanEntry.listFrom(payload.optJSONArray("plans") ?: error("no plans array"))

        assertEquals(2, plans.size)
        assertEquals("default", plans[0].id)
        assertEquals(200_000L, plans[0].limitTokens)
        assertEquals(60, plans[0].rpmLimit)
        assertEquals(100_000, plans[0].tpmLimit)
        assertEquals("monthly", plans[0].period)
        assertTrue(plans[0].hardCutoff)
        assertTrue(plans[0].allowedModels.isEmpty())

        assertEquals(500_000L, plans[1].limitTokens)
        assertEquals(listOf("claude-sonnet-4", "gpt-5"), plans[1].allowedModels)
        assertFalse(plans[1].hardCutoff)
    }

    /**
     * One request-details row nests its latency in `latency.{ttft,total}` and
     * its token counts in `tokens.*`, and its loop warning is a string. The
     * flat parser read 0 ms and 0 tokens off a row the gateway had fully
     * populated (`internal/handlers` `detailListItem`).
     */
    @Test
    fun `request detail row reads the nested latency and tokens`() {
        val row = RequestDetailRow.from(
            JSONObject(
                """
                {
                  "id": "req-1",
                  "timestamp": "2026-12-03T12:00:00.000Z",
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

    /** A row with none of the optional blocks still parses to the empty row. */
    @Test
    fun `request detail row without latency or tokens stays zero and silent`() {
        val row = RequestDetailRow.from(JSONObject("""{"id":"req-2","status":"error"}"""))

        assertEquals("req-2", row.id)
        assertEquals(0L, row.durationMs)
        assertNull(row.ttftMs)
        assertEquals(0L, row.promptTokens)
        assertEquals(0L, row.savedTokens)
        assertFalse(row.loopWarning)
    }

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