package go.ninerouter.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /**
     * The commandCode / codex / minimax windows do not carry
     * `remainingPercentage`: they carry `percentage` (the used share, signed
     * by `percentageIsUsed`) and `remaining` as a count
     * (`internal/handlers/dashboard/usage_providers.go`, `commandCodeWindow`).
     * A row that reads the count as the share showed "40% left" on a window
     * 20% used; the web's `getRemainingPercentage` order is what fixes it.
     */
    @Test
    fun `window rows read the used percentage inverted into a remaining share`() {
        val body = JSONObject(
            """
            {
              "quotas": {
                "messages": {
                  "used": 10, "total": 50,
                  "remaining": 40,
                  "percentage": 20, "colorPercentage": 80,
                  "percentageIsUsed": true
                },
                "credits": {
                  "used": 60, "total": 100,
                  "remaining": 40,
                  "percentage": 60,
                  "percentageIsUsed": false
                }
              }
            }
            """.trimIndent(),
        )

        val rows = QuotaRow.listFrom(body.optJSONObject("quotas"))

        assertEquals(80, rows.first { it.name == "messages" }.remainingPercent)
        assertEquals(20, rows.first { it.name == "messages" }.usedPercent)
        // A percentage that is already the remaining share passes through.
        assertEquals(60, rows.first { it.name == "credits" }.remainingPercent)
    }

    /**
     * `isCreditBalance` is the gateway's flag (`usage_providers.go`), and the
     * only one it writes. The old spelling (`isCredit`) parsed false on every
     * real row, so a wallet balance drew as an ordinary quota bar.
     */
    @Test
    fun `credit balance rows are marked from the gateway flag`() {
        val body = JSONObject(
            """
            {
              "quotas": {
                "Balance (USD)": {
                  "used": 3.5, "total": 10,
                  "remainingPercentage": 100,
                  "isCreditBalance": true,
                  "currency": "USD"
                },
                "session (5h)": {"used": 120, "total": 500, "remainingPercentage": 76}
              }
            }
            """.trimIndent(),
        )

        val rows = QuotaRow.listFrom(body.optJSONObject("quotas"))

        assertTrue(rows.first { it.name == "Balance (USD)" }.isCredit)
        assertFalse(rows.first { it.name == "session (5h)" }.isCredit)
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