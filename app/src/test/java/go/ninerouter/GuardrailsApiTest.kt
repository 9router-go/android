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
 * Pins the wire shapes the gateway's guardrail handlers actually write, and
 * the one query parameter its policy list route cannot be read without.
 *
 * The fixtures are the rows `internal/db/guardrails.go` serializes
 * (`guardrailPolicyColumns`, the `GuardrailPolicy`/`GuardrailLog` structs),
 * not a convenient shape: `config` is a **JSON string** holding
 * `{detectors, action, customPatterns}`, stored verbatim, so a parser that
 * reads the detectors off the row instead of out of the string reads empty
 * lists forever and the screen renders rows that claim a policy has no
 * detectors.
 *
 * The policy list route (`HandleGetGuardrailPolicies`) requires `scope` and
 * validates it against exactly `global, provider, model, chain, apikey`; a
 * scope-less call answers 400. Both halves are pinned here: the parser, and
 * the URL the client builds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuardrailsApiTest {

    // ── /api/guardrails/policies?scope=… ───────────────────────────────

    @Test
    fun `policy rows read the fields the gateway writes`() {
        val payload = JSONArrayOf(
            """{"id":"g1","tenantId":"default","scope":"global","scopeId":"",
                "name":"Block card numbers","enabled":true,
                "config":"{\"detectors\":[\"pii\"],\"action\":\"mask\",\"customPatterns\":[]}",
                "createdAt":"2026-12-01T10:00:00Z","updatedAt":"2026-12-01T10:00:00Z"}""",
        )

        val policies = GuardrailPolicy.listFrom(payload)

        assertEquals(1, policies.size)
        val policy = policies[0]
        assertEquals("g1", policy.id)
        assertEquals("Block card numbers", policy.name)
        assertEquals("global", policy.scope)
        assertEquals("", policy.scopeId)
        assertTrue(policy.enabled)
        // config is the gateway's stored string, kept verbatim — not flattened.
        assertEquals(
            """{"detectors":["pii"],"action":"mask","customPatterns":[]}""",
            policy.config,
        )
        // The detectors and the action are parsed out of that string, which
        // is the only place they exist.
        assertEquals(listOf("pii"), policy.detectors)
        assertEquals("mask", policy.action)
        assertEquals("2026-12-01T10:00:00Z", policy.createdAt)
    }

    /**
     * A row with no `action` in its config defaults to `log_only`: the
     * gateway's engine treats an absent action as the non-destructive one
     * (`guardrails/engine.go`), and rendering "" would claim no action.
     */
    @Test
    fun `a policy with no action in config reads log_only`() {
        val payload = JSONArrayOf(
            """{"id":"g2","scope":"provider","scopeId":"glm","name":"Secrets",
                "enabled":true,"config":"{\"detectors\":[\"secrets\"]}","createdAt":""}""",
        )

        val policy = GuardrailPolicy.listFrom(payload).single()

        assertEquals(listOf("secrets"), policy.detectors)
        assertEquals("log_only", policy.action)
    }

    /**
     * A row bound to one subject keeps its `scopeId`: the list route reads
     * the whole scope precisely so these rows are visible, and a client
     * that grouped by scope alone would lose which key or model a policy
     * applies to.
     */
    @Test
    fun `a subject-bound policy keeps its scopeId`() {
        val payload = JSONArrayOf(
            """{"id":"g3","scope":"apikey","scopeId":"sk_prod_9f2",
                "name":"Prod key injection watch","enabled":false,
                "config":"{\"detectors\":[\"injection\",\"custom\"],\"action\":\"block\"}",
                "createdAt":"2026-12-02T08:00:00Z"}""",
        )

        val policy = GuardrailPolicy.listFrom(payload).single()

        assertEquals("apikey", policy.scope)
        assertEquals("sk_prod_9f2", policy.scopeId)
        assertFalse(policy.enabled)
        assertEquals(listOf("injection", "custom"), policy.detectors)
        assertEquals("block", policy.action)
    }

    @Test
    fun `an empty scope answer reads as no rows`() {
        // The gateway writes `null` for an empty slice (Go marshals a nil slice
        // as null). The contract lives in ApiClient.getArray, which falls back
        // to an empty array when the body is not an array
        // (`runCatching { JSONArray(text) }`); this pins that the rows the app
        // renders from that fallback are none.
        val parsed = runCatching { org.json.JSONArray("null") }
            .getOrDefault(org.json.JSONArray())
        assertTrue(GuardrailPolicy.listFrom(parsed).isEmpty())
        assertTrue(GuardrailPolicy.listFrom(org.json.JSONArray()).isEmpty())
    }

    // ── /api/guardrails/logs ───────────────────────────────────────────

    @Test
    fun `audit log rows read the decision fields the gateway writes`() {
        val payload = JSONArrayOf(
            """{"id":"l1","tenantId":"default","requestId":"req_7a","apiKeyId":"sk_prod_9f2",
                "provider":"claude","model":"claude-opus-4",
                "detector":"secrets","direction":"request","action":"mask","severity":"high",
                "reason":"api-key pattern in user prompt","findings":"[{\"start\":12,\"end\":32}]",
                "createdAt":"2026-12-02T09:14:00Z"}""",
        )

        val logs = GuardrailLog.listFrom(payload)

        val log = logs.single()
        assertEquals("l1", log.id)
        assertEquals("secrets", log.detector)
        assertEquals("request", log.direction)
        assertEquals("mask", log.action)
        assertEquals("high", log.severity)
        assertEquals("api-key pattern in user prompt", log.reason)
        assertEquals("2026-12-02T09:14:00Z", log.createdAt)
    }

    @Test
    fun `a log row without optional fields reads empty not null`() {
        // severity, reason and requestId are `omitempty` on the Go struct:
        // a minimal row is a row with no severity, not a parse failure.
        val payload = JSONArrayOf(
            """{"id":"l2","detector":"injection","direction":"response","action":"log_only",
                "createdAt":"2026-12-02T09:15:00Z"}""",
        )

        val log = GuardrailLog.listFrom(payload).single()

        assertEquals("", log.severity)
        assertEquals("", log.reason)
        assertEquals("log_only", log.action)
    }

    // ── the URLs the client builds ─────────────────────────────────────

    /**
     * The policy list route 400s a scope-less call and an unknown scope,
     * so the scope set and the query parameter are both load-bearing: a
     * request that drops either answers 400 and the app reads it as an
     * empty list, which is indistinguishable from a gateway with no
     * policies. The five scopes are the handler's own validated set.
     */
    @Test
    fun `the scope set is the handler's validated set`() {
        assertEquals(
            listOf("global", "provider", "model", "chain", "apikey"),
            DashboardApi.GUARDRAIL_SCOPES,
        )
    }

    @Test
    fun `the policy list url carries the scope the route requires`() {
        assertEquals(
            "/api/guardrails/policies?scope=global",
            DashboardApi.guardrailPoliciesUrl("global"),
        )
        assertEquals(
            "/api/guardrails/policies?scope=apikey",
            DashboardApi.guardrailPoliciesUrl("apikey"),
        )
    }

    @Test
    fun `the policy list url percent-encodes the scope rather than plus-ing it`() {
        // A scope is drawn from the fixed set, so this is inert today; it
        // pins the encoder so a future caller-supplied scope cannot read
        // back a "+" the gateway would refuse as an unknown scope.
        assertEquals(
            "/api/guardrails/policies?scope=global%20provider",
            DashboardApi.guardrailPoliciesUrl("global provider"),
        )
    }

    @Test
    fun `the audit log url carries its limit`() {
        assertEquals("/api/guardrails/logs?limit=50", DashboardApi.guardrailLogsUrl(50))
        assertEquals("/api/guardrails/logs?limit=100", DashboardApi.guardrailLogsUrl(100))
    }

    // ── helpers ────────────────────────────────────────────────────────

    private fun JSONArrayOf(vararg rows: String): org.json.JSONArray =
        org.json.JSONArray("[" + rows.joinToString(",") + "]")
}