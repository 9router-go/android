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
 * Pins the parsing of the three dashboard reads this app reproduces natively:
 * usage by client key, a provider's live quotas, model health and resilience.
 *
 * These are pure JSON→object conversions, and every one of them fails silently:
 * a field named differently in the gateway's response than here parses as 0 or
 * "" and the screen renders an empty panel over a gateway that answered. The
 * fixtures below are the shapes the upstream handlers actually write
 * (`internal/handlers/dashboard/usage*.go`, `models_health.go`,
 * `resilience.go`), not an invented convenient one.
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

    // ── resilience ───────────────────────────────────────────────────────

    @Test
    fun `resilience reads breakers and gates`() {
        val body = JSONObject(
            """
            {
              "breakers": [
                {"name":"claude","state":"open","failureCount":5,"successCount":0,"retryAfterMs":4200,"openedAt":"2026-12-01T09:00:00Z"},
                {"name":"glm","state":"closed","failureCount":0,"successCount":9,"retryAfterMs":0}
              ],
              "semaphore": [
                {"key":"glm/acc-1","running":3,"queued":2,"maxConcurrency":4},
                {"key":"claude/acc-9","running":0,"queued":0,"maxConcurrency":2}
              ]
            }
            """.trimIndent(),
        )

        val status = ResilienceStatus.from(body)

        assertTrue(status.anyOpen)
        assertTrue(status.anyQueued)
        val open = status.breakers.first { it.name == "claude" }
        assertTrue(open.isOpen)
        assertEquals(5, open.failureCount)
        // Rounded up: 4200ms is 5s of waiting, not 4.
        assertEquals(5L, open.retryAfterSeconds)
        val gate = status.semaphore.first { it.key == "glm/acc-1" }
        assertEquals(3, gate.running)
        assertEquals(2, gate.queued)
        // 3 of 4 in flight is queued but not at the ceiling - the gate is
        // saturated only when running has reached maxConcurrency.
        assertFalse(gate.atCapacity)
        assertTrue(status.semaphore[1].let { it.maxConcurrency > 0 && !it.atCapacity })
    }

    @Test
    fun `a gate reports at-capacity only when running has reached the ceiling`() {
        val status = ResilienceStatus.from(
            JSONObject(
                """{"semaphore":[{"key":"a","running":4,"queued":1,"maxConcurrency":4}]}""",
            ),
        )

        assertTrue(status.semaphore[0].atCapacity)
        assertTrue(status.anyQueued)
    }

    @Test
    fun `a resilience body with an unwired layer reads empty`() {
        val status = ResilienceStatus.from(JSONObject("{}"))

        assertFalse(status.anyOpen)
        assertFalse(status.anyQueued)
        assertTrue(status.breakers.isEmpty())
        assertTrue(status.semaphore.isEmpty())
    }

    @Test
    fun `a breaker with no state is not open`() {
        val status = ResilienceStatus.from(JSONObject("""{"breakers":[{"name":"x"}]}"""))

        assertFalse(status.breakers[0].isOpen)
        assertEquals(0L, status.breakers[0].retryAfterSeconds)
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