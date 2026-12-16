package go.ninerouter.app

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import java.net.URLDecoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pins the wire shapes the gateway's audit handlers actually write, and the
 * rows the card paints from them.
 *
 * The fixtures are `auditEntryJSON` as `toAuditJSON` serializes it
 * (`internal/handlers/dashboard/audit.go:280-302`) and the `HandleAuditList`
 * / `HandleAuditStatus` envelopes — not a convenient shape. Several field
 * names are snake_case (`actor_type`, `actor_id`, `status_code`,
 * `resource_type`, `resource_id`), so a parser written from this client's
 * camelCase habit reads every one of them as empty: the row would lose its
 * actor, its target and its status code, which is the whole content of an
 * audit row. The cursor is the gateway's own `time|id` marker and only
 * arrives on a full page, so both halves are pinned.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AuditTrailTest {

    /**
     * The shape `toAuditJSON` writes for a row the dashboard's own middleware
     * recorded: every field the struct carries, snake_case spellings and all.
     */
    private val entryJson = """
        {
          "id": "aud_01HQ8Z",
          "time": "2026-12-05T09:14:00.123456Z",
          "action": "key.create",
          "outcome": "success",
          "severity": "info",
          "actor_type": "cli",
          "actor_id": "local-cli",
          "client_ip": "127.0.0.1",
          "user_agent": "9router-android/1.4",
          "method": "POST",
          "route": "/api/keys",
          "status_code": 201,
          "resource_type": "apikey",
          "resource_id": "sk_prod_9f2",
          "request_id": "req_7a",
          "trace_id": "",
          "span_id": "",
          "details": {"keyName": "prod"},
          "chain_id": "chain_local",
          "chain_seq": 12,
          "hash": "9f2c..."
        }
    """.trimIndent()

    // ── AuditEntry.from ───────────────────────────────────────────────

    @Test
    fun `audit rows read the fields the gateway writes`() {
        val entry = AuditEntry.from(JSONObject(entryJson))

        assertEquals("aud_01HQ8Z", entry.id)
        assertEquals("2026-12-05T09:14:00.123456Z", entry.time)
        assertEquals("key.create", entry.action)
        assertEquals("success", entry.outcome)
        assertEquals("info", entry.severity)
        assertEquals("cli", entry.actorType)
        // The snake_case spellings, verbatim: reading actorId off an
        // "actorId" key reads empty on every row the gateway writes.
        assertEquals("local-cli", entry.actorId)
        assertEquals("127.0.0.1", entry.clientIp)
        assertEquals("POST", entry.method)
        assertEquals("/api/keys", entry.route)
        assertEquals(201, entry.statusCode)
        assertEquals("apikey", entry.resourceType)
        assertEquals("sk_prod_9f2", entry.resourceId)
        assertEquals("local-cli", entry.actor)
        assertEquals("apikey/sk_prod_9f2", entry.target)
    }

    /**
     * A row the gateway wrote with only the type-level fields still names who
     * and what: the actor falls back to the actor type and the target to the
     * route, both of which a mutating request always carries.
     */
    @Test
    fun `a row without the optional fields still names its actor and target`() {
        val entry = AuditEntry.from(
            JSONObject(
                """
                {
                  "id": "aud_01HQ9A",
                  "time": "2026-12-05T09:20:11Z",
                  "action": "tunnel.enable",
                  "outcome": "success",
                  "actor_type": "session",
                  "method": "POST",
                  "route": "/api/tunnel/enable",
                  "status_code": 200
                }
                """.trimIndent(),
            ),
        )

        assertEquals("session", entry.actor)
        assertEquals("/api/tunnel/enable", entry.target)
        assertEquals("", entry.actorId)
        assertEquals("", entry.severity)
        assertEquals(200, entry.statusCode)
    }

    /** A row naming neither actor field shows a dash rather than nothing. */
    @Test
    fun `a row with no actor at all reads a dash`() {
        val entry = AuditEntry.from(
            JSONObject("""{"id":"x","action":"stage.binary","method":"POST","route":"/api/headroom/start","status_code":200}"""),
        )
        assertEquals("-", entry.actor)
        assertEquals("/api/headroom/start", entry.target)
    }

    // ── AuditPage.from ────────────────────────────────────────────────

    /**
     * The empty-log case, in the three shapes a body can take: an empty
     * array, Go's null for a nil slice, and the key absent entirely. All
     * three are a gateway that answered with nothing recorded, which the card
     * draws as its empty line — never as an error.
     */
    @Test
    fun `an empty answer reads as no rows and no cursor`() {
        listOf(
            """{"entries":[]}""",
            """{"entries":null}""",
            """{}""",
        ).forEach { body ->
            val page = AuditPage.from(JSONObject(body))
            assertTrue("rows for $body", page.entries.isEmpty())
            assertEquals("cursor for $body", null, page.nextCursor)
        }
    }

    /**
     * The cursor only arrives on a full page (`len(rows) == limit`), and it
     * is the gateway's own `time|id` marker. It has to survive the query
     * encoding intact: the gateway answers 400 "invalid cursor" for a value
     * its parser cannot split.
     */
    @Test
    fun `the cursor round-trips through the list url`() {
        val page = AuditPage.from(
            JSONObject(
                """
                {
                  "entries": [
                    {"id":"aud_01HQ8Z","time":"2026-12-05T09:14:00.123456Z",
                     "action":"key.create","outcome":"success","severity":"info",
                     "actor_type":"cli","actor_id":"local-cli","method":"POST",
                     "route":"/api/keys","status_code":201,
                     "resource_type":"apikey","resource_id":"sk_prod_9f2"}
                  ],
                  "next_cursor": "2026-12-05T09:14:00.123456Z|aud_01HQ8Z"
                }
                """.trimIndent(),
            ),
        )

        val cursor = page.nextCursor
        assertEquals("2026-12-05T09:14:00.123456Z|aud_01HQ8Z", cursor)

        val url = DashboardApi.auditEntriesUrl(limit = 50, cursor = cursor)
        assertTrue("cursor param in $url", url.contains("cursor="))
        // The pipe is encoded, and the value survives a decoder's split.
        val encoded = url.substringAfter("cursor=")
        assertTrue("encoded pipe in $encoded", !encoded.contains("|"))
        assertTrue("percent-encoded pipe in $encoded", encoded.contains("%7C"))
        val decoded = URLDecoder.decode(encoded, "UTF-8")
        assertEquals("2026-12-05T09:14:00.123456Z|aud_01HQ8Z", decoded)
        val (time, id) = decoded.split("|")
        assertEquals("2026-12-05T09:14:00.123456Z", time)
        assertEquals("aud_01HQ8Z", id)
    }

    // ── the URLs the client builds ────────────────────────────────────

    /**
     * The three routes as the gateway registers them
     * (`internal/handlers/router.go:959-962`). A call to a shorter spelling
     * 404s, and an audit card that 404s reads as an empty trail.
     */
    @Test
    fun `the audit urls are the routes the gateway registers`() {
        assertEquals("/api/audit/status", DashboardApi.auditStatusUrl())
        assertEquals(
            "/api/audit?limit=50",
            DashboardApi.auditEntriesUrl(limit = 50),
        )
        assertEquals(
            "/api/audit?limit=100&cursor=2026-12-05T09%3A14%3A00Z%7Caud_01HQ8Z",
            DashboardApi.auditEntriesUrl(limit = 100, cursor = "2026-12-05T09:14:00Z|aud_01HQ8Z"),
        )
    }

    // ── AuditStatus.from ──────────────────────────────────────────────

    @Test
    fun `the recorder status reads retention and the row count`() {
        val status = AuditStatus.from(
            JSONObject(
                """
                {
                  "stats": {"enabled": true, "chain_id": "chain_local",
                            "queued": 0, "written": 1204, "failed": 0, "dropped": 0},
                  "retention_days": 30,
                  "otlp": {"enabled": false}
                }
                """.trimIndent(),
            ),
        )

        assertTrue(status.enabled)
        assertEquals(30, status.retentionDays)
        assertEquals(1204L, status.written)
    }

    /**
     * A nil recorder answers `stats.enabled=false`: that is the gateway
     * reporting auditing is off, which the card shows as its own line. A
     * parser that read the flag off a top-level `enabled` would claim the
     * trail is off on every gateway.
     */
    @Test
    fun `an absent recorder is the gateway reporting off, not an error`() {
        val status = AuditStatus.from(
            JSONObject(
                """
                {
                  "stats": {"enabled": false, "queued": 0, "written": 0, "failed": 0, "dropped": 0},
                  "retention_days": 30,
                  "otlp": {"enabled": false}
                }
                """.trimIndent(),
            ),
        )

        assertEquals(false, status.enabled)
        assertEquals(30, status.retentionDays)
    }

    // ── the card's rows ───────────────────────────────────────────────

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        go.ninerouter.app.R.style.AppTheme,
    )

    /**
     * The whole card, driven from a fixture page: a parsed `/api/audit`
     * answer paints one row per entry with the fields in order, the empty
     * line hides while rows exist, and a refused read paints the gateway's
     * own reason instead.
     */
    @Test
    fun `audit rows paint the card from a fixture page`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(go.ninerouter.app.R.layout.fragment_home, null)
        val card = view.findViewById<View>(go.ninerouter.app.R.id.audit_trail_card)
        check(card != null) { "the audit trail card is missing from the home layout" }

        val page = AuditPage.from(
            JSONObject(
                """
                {
                  "entries": [
                    {"id":"aud_01HQ8Z","time":"2026-12-05T09:14:00.123456Z",
                     "action":"key.create","outcome":"success","severity":"info",
                     "actor_type":"cli","actor_id":"local-cli","method":"POST",
                     "route":"/api/keys","status_code":201,
                     "resource_type":"apikey","resource_id":"sk_prod_9f2"},
                    {"id":"aud_01HQ9A","time":"2026-12-05T09:20:11Z",
                     "action":"tunnel.enable","outcome":"denied","severity":"warning",
                     "actor_type":"session","actor_id":"","method":"POST",
                     "route":"/api/tunnel/enable","status_code":403,
                     "resource_type":"","resource_id":""}
                  ]
                }
                """.trimIndent(),
            ),
        )
        val status = AuditStatus.from(
            JSONObject("""{"stats":{"enabled":true,"written":1204},"retention_days":30}"""),
        )

        val section = AuditTrailSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        section.render(page, status)

        val list = card.findViewById<LinearLayout>(go.ninerouter.app.R.id.audit_trail_list)
        check(list.childCount == page.entries.size) {
            "one row per entry; got ${list.childCount} for ${page.entries.size}"
        }
        check(card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_empty).visibility == View.GONE) {
            "rows exist; the empty line hides"
        }
        check(card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_error).visibility == View.GONE) {
            "the read answered; the error line hides"
        }
        // The retention line is the gateway's own report, not an invented one.
        val summary = card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_summary)
        check(summary.text.toString().contains("30 days")) { "retention line: ${summary.text}" }
        check(summary.text.toString().contains("1204")) { "written count: ${summary.text}" }

        // One row: action · actor · target above, the when/how/result below.
        val first = list.getChildAt(0) as LinearLayout
        val line1 = (first.getChildAt(0) as TextView).text.toString()
        check(line1.contains("key.create")) { "row action: $line1" }
        check(line1.contains("local-cli")) { "row actor: $line1" }
        check(line1.contains("apikey/sk_prod_9f2")) { "row target: $line1" }
        val line2 = (first.getChildAt(1) as TextView).text.toString()
        check(line2.contains("success")) { "row outcome: $line2" }
        check(line2.contains("2026-12-05T09:14:00.123456Z")) { "row time: $line2" }
        check(line2.contains("POST /api/keys")) { "row method and route: $line2" }
        check(line2.contains("201")) { "row status: $line2" }

        // No rows: the empty line says so, and the summary still reads.
        section.render(AuditPage.empty(), status)
        check(list.childCount == 0) { "an empty page paints no rows" }
        check(card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_empty).visibility == View.VISIBLE) {
            "an empty page says so"
        }

        // A refused read is the gateway's own sentence, never "no entries".
        section.renderError("gateway is not running")
        check(card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_error).visibility == View.VISIBLE) {
            "a refused read shows the error line"
        }
        check(
            card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_error).text.toString()
                .contains("gateway is not running"),
        ) { "the error carries the gateway's reason" }
        check(card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_empty).visibility == View.GONE) {
            "an unanswered read is not an empty trail"
        }

        // Auditing off is the gateway's report, drawn as its own line.
        section.render(
            AuditPage.empty(),
            AuditStatus.from(JSONObject("""{"stats":{"enabled":false},"retention_days":30}""")),
        )
        check(
            card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_summary).text.toString()
                .contains("off", ignoreCase = true),
        ) { "the off line: ${summary.text}" }
    }

    /**
     * A full page is not the whole trail, and says so.
     *
     * The card asks for AUDIT_LIMIT rows and the gateway answers
     * `next_cursor` exactly when the page filled — the gateway saying there
     * is more. Rendering the 50 rows bare reads as a 50-row trail, so the
     * summary now names the shown count as the newest slice of a longer one.
     * The fixture is a full 50-row page with the cursor riding on it.
     */
    @Test
    fun `a page with a cursor names the shown rows as partial`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(go.ninerouter.app.R.layout.fragment_home, null)
        val card = view.findViewById<View>(go.ninerouter.app.R.id.audit_trail_card)
        check(card != null) { "the audit trail card is missing from the home layout" }

        val rows = org.json.JSONArray()
        repeat(50) { i ->
            rows.put(
                JSONObject(
                    """{"id":"aud_$i","action":"key.create","outcome":"success",
                        "method":"POST","route":"/api/keys","status_code":201}""",
                ),
            )
        }
        val page = AuditPage.from(
            JSONObject()
                .put("entries", rows)
                .put("next_cursor", "2026-12-05T09:14:00.123456Z|aud_01HQ8Z"),
        )
        check(page.nextCursor != null) { "the fixture page must carry a cursor" }

        val section = AuditTrailSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        section.render(page, null)

        val summary = card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_summary)
        check(summary.text.toString().contains("newest 50")) {
            "the summary must name the shown rows and say more exist: ${summary.text}"
        }
    }

    /** The verify line reads the report's own answer: ok, broken, or 503. */
    @Test
    fun `the verify line reports the gateway's own answer`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(go.ninerouter.app.R.layout.fragment_home, null)
        val card = view.findViewById<View>(go.ninerouter.app.R.id.audit_trail_card)
        val section = AuditTrailSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        val result = card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_verify_result)

        section.renderVerify(
            ApiClient.Result.Ok(
                JSONObject("""{"ok":true,"chains":1,"entries":1204,"breaks":[],"verified_at":"2026-12-05T09:30:00Z"}"""),
            ),
        )
        check(result.text.toString().contains("1204 entries")) { "ok line: ${result.text}" }
        check(result.text.toString().contains("1 chains")) { "chain count: ${result.text}" }

        section.renderVerify(
            ApiClient.Result.Ok(
                JSONObject(
                    """{"ok":false,"chains":1,"entries":1204,
                        "breaks":[{"chain_id":"chain_local","seq":12,
                                   "entry_id":"aud_01HQ8Z","reason":"hash mismatch: row was modified"}]}""",
                ),
            ),
        )
        check(result.text.toString().contains("broken")) { "broken line: ${result.text}" }
        check(result.text.toString().contains("hash mismatch")) { "first break reason: ${result.text}" }

        // The gateway caps verification at maxBreaks and flags the answer
        // truncated, so the painted count is a floor: a tampered chain that
        // broke past the cap read as exactly 100 breaks.
        section.renderVerify(
            ApiClient.Result.Ok(
                JSONObject(
                    """{"ok":false,"truncated":true,
                        "breaks":[{"chain_id":"chain_local","seq":12,
                                   "entry_id":"aud_01HQ8Z","reason":"hash mismatch: row was modified"}]}""",
                ),
            ),
        )
        val truncated = result.text.toString()
        check(truncated.contains("at least 1 break")) { "truncated line: $truncated" }
        check(truncated.contains("verification stopped at the cap")) { "cap wording: $truncated" }
        check(truncated.contains("hash mismatch")) { "first break reason: $truncated" }

        // The 503 is the gateway saying the trail is not enabled — reported as
        // unavailable, which is not the same sentence as a broken chain.
        section.renderVerify(
            ApiClient.Result.Refused(503, "audit trail is not enabled on this gateway"),
        )
        check(result.text.toString().contains("unavailable")) { "503 line: ${result.text}" }
        check(
            result.text.toString().contains("audit trail is not enabled on this gateway"),
        ) { "the 503 reason: ${result.text}" }
    }

    /**
     * A failed read clears the last verify line.
     *
     * The verify line is painted by the verify button, which survives a
     * re-read of the card: a "Chain verified: 1204 entries" answer left in
     * place under a card that just failed to read reads as a verified chain
     * over an error. renderError must reset the same fields render() does,
     * the verify line and the button included.
     */
    @Test
    fun `a failed read clears the last verify line`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(go.ninerouter.app.R.layout.fragment_home, null)
        val card = view.findViewById<View>(go.ninerouter.app.R.id.audit_trail_card)
        check(card != null) { "the audit trail card is missing from the home layout" }

        val section = AuditTrailSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        val result = card.findViewById<TextView>(go.ninerouter.app.R.id.audit_trail_verify_result)
        val verifyBtn = card.findViewById<View>(go.ninerouter.app.R.id.audit_trail_verify)

        section.renderVerify(
            ApiClient.Result.Ok(
                JSONObject("""{"ok":true,"chains":1,"entries":1204,"breaks":[]}"""),
            ),
        )
        check(result.text.toString().contains("1204 entries")) { "ok line: ${result.text}" }

        section.renderError("gateway refused")

        check(result.text.toString().isEmpty()) {
            "the last verify line survives the failed read: ${result.text}"
        }
        check(!verifyBtn.isEnabled) { "verify stays offered on a card whose read failed" }
    }

    /**
     * A one-day, one-row trail reads singular.
     *
     * The retention line baked both counts into one plural spelling, so the
     * first armed gateway an operator sees reads "Retention 1 days · 1 rows
     * written". The card's quantities are the plurals the rest of the corpus
     * uses, selected on the written count — the one that sits at 1 on every
     * fresh gateway, where the plural spelling shows.
     */
    @Test
    fun `a one-day one-row trail reads singular`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(go.ninerouter.app.R.layout.fragment_home, null)
        val card = view.findViewById<View>(go.ninerouter.app.R.id.audit_trail_card)
        check(card != null) { "the audit trail card is missing from the home layout" }

        val section = AuditTrailSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        val line = section.statusLine(AuditStatus(enabled = true, retentionDays = 1, written = 1))
        check(!line.contains("1 days")) { "retention line: $line" }
        check(!line.contains("1 rows")) { "written count: $line" }
    }
}