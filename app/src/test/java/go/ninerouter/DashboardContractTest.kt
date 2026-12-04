package go.ninerouter.app

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the parsing of the plans list and the request-details rows — the two
 * gateway reads whose wire shapes this app previously had wrong.
 *
 * Both fail silently: a field named differently in the gateway's response than
 * here parses as 0 or "" and whatever screen consumes the result renders an
 * empty table over a gateway that answered. The fixtures are the shapes the
 * upstream handlers write (`internal/handlers/dashboard/plans.go`,
 * `internal/handlers/usage_stats.go`), not an invented convenient one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardContractTest {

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
}