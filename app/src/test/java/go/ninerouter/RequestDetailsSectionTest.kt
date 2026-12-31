package go.ninerouter.app

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import go.ninerouter.app.R

/**
 * The Request Details card, proven from the gateway's own payload shapes.
 *
 * The parsers are pinned elsewhere; what this class pins is the binding between
 * them and the card: that a page of the live envelope paints one row per
 * request with the loop-warning and saved-token badges on it, that an empty
 * window and a gateway that did not answer draw different things, and that a
 * tap on a row reports the request it belongs to. The fixtures are the shapes
 * `HandleRequestDetails` and `HandleRequestDetail` actually write, so the card
 * is exercised against rows the gateway really sends rather than against a
 * convenient one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RequestDetailsSectionTest {
    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /**
     * The live envelope: `details` is the array key the handler writes, `total`
     * and `offset` ride beside it, and the token counts are the snake_case
     * names the stored `TokensJSON` carries.
     */
    private fun envelope(): JSONObject = JSONObject(
        """
        {
          "details": [
            {
              "id": "req-1",
              "timestamp": "2026-12-03T12:00:00Z",
              "provider": "claude",
              "model": "claude-sonnet-4",
              "account": "Default",
              "status": "success",
              "latency": {"ttft": 320, "total": 4820},
              "tokens": {"prompt_tokens": 1200, "completion_tokens": 300, "saved_tokens": 40},
              "cost": 0.0123,
              "loopWarning": "repeated tool call"
            },
            {
              "id": "req-2",
              "timestamp": "2026-12-03T11:58:00Z",
              "provider": "openai",
              "model": "gpt-5.5",
              "status": "error",
              "latency": {"ttft": 0, "total": 900},
              "tokens": {"prompt_tokens": 0, "completion_tokens": 0}
            }
          ],
          "total": 37,
          "limit": 20,
          "offset": 0
        }
        """.trimIndent(),
    )

    private fun card(): View {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.request_details_card)
        check(card != null) { "the request details card is missing from the home layout" }
        return card
    }

    private fun section(card: View, onOpen: (RequestDetailRow) -> Unit): RequestDetailsSection =
        RequestDetailsSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            onOpen,
            DashboardApi(themedContext()),
        )

    @Test
    fun `the live envelope paints one row per request, with the badges`() {
        val page = RequestDetailsPage.from(envelope())
        val card = card()
        val opened = mutableListOf<String>()
        section(card, { opened.add(it.id) }).render(page)

        val list = card.findViewById<LinearLayout>(R.id.request_details_list)
        check(list.childCount == page.rows.size) {
            "one row per request; got ${list.childCount} for ${page.rows.size}"
        }
        // The count names the page it is showing and the window it came from:
        // the dashboard's table holds the other seventeen.
        val count = card.findViewById<TextView>(R.id.request_details_count)
        check(count.text.toString() == "2 of 37 requests") { "count reads ${count.text}, want 2 of 37 requests" }

        val first = list.getChildAt(0) as LinearLayout
        val title = (first.getChildAt(0) as TextView).text.toString()
        val meta = (first.getChildAt(1) as TextView).text.toString()
        check(title == "claude-sonnet-4") { "row title: $title" }
        // Tokens are the snake_case counts the gateway sent, not zeroes.
        check(meta.contains("1,200 in · 300 out")) { "row tokens: $meta" }
        check(meta.contains("4.8 s")) { "row duration: $meta" }
        check(meta.contains("$0.0123")) { "row cost: $meta" }
        check(meta.contains("loop warning")) { "loop badge: $meta" }
        check(meta.contains("40 tokens saved")) { "saved badge: $meta" }
        // Status is the word the gateway sent, not a code it did not.
        check(meta.contains("success")) { "row status: $meta" }

        // A tap reports the request the operator chose.
        first.performClick()
        check(opened == listOf("req-1")) { "tap opened $opened" }
    }

    /** The list row and the sheet spell one request's duration the same way. */
    @Test
    fun `the row and its sheet state one duration`() {
        val envelope = JSONObject(
            """
            {
              "details": [
                {
                  "id": "req-3",
                  "model": "claude-sonnet-4",
                  "status": "success",
                  "latency": {"total": 1500}
                }
              ],
              "total": 1,
              "offset": 0
            }
            """.trimIndent(),
        )
        val card = card()
        section(card, {}).render(RequestDetailsPage.from(envelope))
        val list = card.findViewById<LinearLayout>(R.id.request_details_list)
        val meta = ((list.getChildAt(0) as LinearLayout).getChildAt(1) as TextView).text.toString()
        check(meta.contains("1.5 s")) { "row duration: $meta" }
        check(!meta.contains("1,500 ms")) { "row duration: $meta" }
    }

    /** A row with no tokens, no cost and no badges carries only what it has. */
    @Test
    fun `a sparse row paints no badge lines`() {
        val page = RequestDetailsPage.from(envelope())
        val card = card()
        section(card, {}).render(page)
        val list = card.findViewById<LinearLayout>(R.id.request_details_list)
        val second = list.getChildAt(1) as LinearLayout
        val meta = (second.getChildAt(1) as TextView).text.toString()
        check(meta == "error · 900 ms") { "sparse row meta: $meta" }
    }

    /**
     * An empty window and a gateway that did not answer are different facts,
     * and the page alone cannot tell them apart: both parse to no rows.
     */
    @Test
    fun `an empty window says so and an unanswered read admits it`() {
        val card = card()
        val empty = RequestDetailsPage.from(JSONObject("""{"details":[],"total":0,"offset":0}"""))
        section(card, {}).render(empty)
        check(card.findViewById<TextView>(R.id.request_details_empty).visibility == View.VISIBLE) {
            "a window with no requests must say so"
        }
        check(card.findViewById<TextView>(R.id.request_details_error).visibility == View.GONE) {
            "an empty window is not a failed read"
        }

        section(card, {}).render(RequestDetailsPage.empty(), answered = false)
        check(card.findViewById<TextView>(R.id.request_details_error).visibility == View.VISIBLE) {
            "a read that failed must name the gateway"
        }
        check(card.findViewById<View>(R.id.request_details_retry).visibility == View.VISIBLE) {
            "a failed read offers the same read again"
        }
        check(card.findViewById<TextView>(R.id.request_details_empty).visibility == View.GONE) {
            "a failed read must not claim an empty window"
        }
        check(card.findViewById<LinearLayout>(R.id.request_details_list).childCount == 0) {
            "a failed read paints no rows"
        }
    }

    /**
     * The detail body the sheet reads, under its `detail` key: the values the
     * list endpoint omits travel only here, and they must survive the unwrap.
     */
    @Test
    fun `the detail body unwraps to the fields the sheet renders`() {
        val body = JSONObject(
            """
            {
              "detail": {
                "id": "req-1",
                "requestedModel": "claude-sonnet-4-20250514",
                "provider": "claude",
                "account": "Default",
                "status": "success",
                "protocol": "OpenAI-Chat",
                "combo": "coding",
                "timestamp": "2026-12-03T12:00:00Z",
                "latency": {"ttft": 320, "total": 4820},
                "tokens": {"prompt_tokens": 1200, "completion_tokens": 300, "saved_tokens": 40},
                "cost": 0.0123,
                "loopWarning": "repeated tool call",
                "request": {"messages": [{"role": "user", "content": "summarise this"}]},
                "response": {"content": "done"}
              }
            }
            """.trimIndent(),
        )

        val detail = body.requestDetailBody() ?: error("the detail key must unwrap to the request itself")
        val fields = RequestDetailSheet.detailFields(detail).toMap()
        check(fields[R.string.request_detail_model] == "claude-sonnet-4-20250514") {
            "the requested model leads: ${fields[R.string.request_detail_model]}"
        }
        check(fields[R.string.request_detail_status] == "success") { "status: $fields" }
        check(fields[R.string.request_detail_protocol] == "OpenAI-Chat") { "protocol: $fields" }
        check(fields[R.string.request_detail_combo] == "coding") { "combo: $fields" }
        check(fields[R.string.request_detail_input] == "1,200") { "tokens in: $fields" }
        check(fields[R.string.request_detail_output] == "300") { "tokens out: $fields" }
        check(fields[R.string.request_detail_saved] == "40") { "tokens saved: $fields" }
        check(fields[R.string.request_detail_duration] == "4.8 s") { "duration: $fields" }
        check(fields[R.string.request_detail_ttft] == "320 ms") { "ttft: $fields" }
        check(fields[R.string.request_detail_cost] == "$0.0123") { "cost: $fields" }
        check(fields[R.string.request_detail_loop] == "repeated tool call") { "loop: $fields" }
        // The payload the list endpoint omits is the reason this route exists.
        check(fields[R.string.request_detail_preview]?.contains("summarise this") == true) {
            "preview carries the request: ${fields[R.string.request_detail_preview]}"
        }
        check(fields[R.string.request_detail_preview]?.contains("done") == true) {
            "preview carries the response: ${fields[R.string.request_detail_preview]}"
        }
    }

    /**
     * The sheet reads the ID through its own row parser, which accepts the
     * `requestId` fallback the list rows are keyed by: a body keyed
     * `requestId` still paints the Request ID row.
     */
    @Test
    fun `a detail body keyed requestId still paints the ID row`() {
        val detail = JSONObject("""{"requestId":"req-9","model":"gpt-5.5","status":"success"}""")
        val fields = RequestDetailSheet.detailFields(detail).toMap()
        check(fields[R.string.request_detail_id] == "req-9") {
            "the id row must fall back to requestId: ${fields[R.string.request_detail_id]}"
        }
    }

    /**
     * An unanswered read carries the gateway's own reason, the way the sibling
     * cache and audit cards do: a 503 refusal is not the static "did not
     * answer" sentence, it is the sentence plus what the gateway said.
     */
    @Test
    fun `an unanswered read names the gateway's reason`() {
        val card = card()
        val detail = RequestDetailsPage.empty()
        section(card, {})
            .render(detail, answered = false, reason = "audit trail is not enabled")
        val error = card.findViewById<TextView>(R.id.request_details_error)
        check(error.visibility == View.VISIBLE) { "a refused read must show the error line" }
        check(error.text.toString().contains("audit trail is not enabled")) {
            "the reason must ride on the error line: ${error.text}"
        }
    }

    /** A body with nothing optional paints no row for it rather than a guess. */
    @Test
    fun `a sparse detail body paints only what it carries`() {
        val detail = JSONObject("""{"detail": {"id": "req-9", "model": "gpt-5.5", "status": "success"}}""")
        val body = detail.requestDetailBody() ?: error("the detail key must unwrap to the request itself")
        val labels = RequestDetailSheet.detailFields(body).map { it.first }
        check(labels == listOf(R.string.request_detail_id, R.string.request_detail_model, R.string.request_detail_status)) {
            "sparse detail rows: $labels"
        }
    }

    /** Milliseconds below a second stay milliseconds, as the web formats them. */
    @Test
    fun `durations format the way the dashboard formats them`() {
        check(RequestDetailSheet.formatDuration(320) == "320 ms") { "320 ms" }
        check(RequestDetailSheet.formatDuration(4820) == "4.8 s") { "4820 ms" }
        check(RequestDetailSheet.formatDuration(null) == "—") { "absent duration" }
    }

    /**
     * The row's counts keep US grouping whatever locale the phone is in.
     *
     * The three string resources this row reads spell their numbers `%,d`. The
     * comma flag is *locale-sensitive*: `Resources.getString(id, args)` formats
     * through the configuration locale, so on a German phone `4,820` comes out
     * `4.820` and `1,200` comes out `1.200`. Every other figure beside them on
     * the same second line is already US-pinned — the cost goes through
     * `String.format(Locale.US, "%.4f", …)` — so the row read two number
     * conventions at once: `1.200 in · 300 out · $0.0123`. de, fr, id, ru and
     * most of Europe write a comma decimal and a dot group separator, which is
     * most of the world; an en_US device never saw it, which is why it shipped.
     *
     * Proven under the German resource configuration, where the old row read
     * `4.820 ms`.
     */
    @Test
    @Config(qualifiers = "de-rDE")
    fun `the row's counts keep US grouping on a comma-decimal phone`() {
        val page = RequestDetailsPage.from(envelope())
        val card = card()
        section(card, {}).render(page)

        val list = card.findViewById<LinearLayout>(R.id.request_details_list)
        val first = list.getChildAt(0) as LinearLayout
        val meta = (first.getChildAt(1) as TextView).text.toString()

        check(meta.contains("4.8 s")) { "row duration: $meta" }
        check(meta.contains("1,200 in · 300 out")) { "row tokens: $meta" }
        check(meta.contains("40 tokens saved")) { "saved badge: $meta" }
    }

    /**
     * onResume re-reads on every return to the tab, and a page that has not
     * changed must not be rebuilt: the rows the card already painted stay the
     * rows it shows, the way the address card's lastAddressSignature guards
     * its rows. Proven by identity — a rebuild inflates fresh row views, so
     * the children after the second render would be new instances.
     */
    @Test
    fun `an unchanged page is not rebuilt`() {
        val page = RequestDetailsPage.from(envelope())
        val card = card()
        val section = section(card, {})
        section.render(page)
        val list = card.findViewById<LinearLayout>(R.id.request_details_list)
        val painted = (0 until list.childCount).map { list.getChildAt(it) }
        check(painted.isNotEmpty()) { "the first render must paint rows" }

        section.render(page)
        check((0 until list.childCount).map { list.getChildAt(it) } == painted) {
            "an unchanged page was rebuilt: the rows on screen are new views"
        }
    }

    /**
     * The preview is the last message sent, then the answer — and the answer
     * is capped, because a stored request body is unbounded and a TextView
     * holding 400 KB of markdown is a scroll the operator cannot get through.
     *
     * The cap is the only thing between the sheet and the whole payload: a
     * 5 KB last message must render as exactly PREVIEW_CHARS characters plus
     * the ellipsis, and a messages array must contribute its LAST message,
     * not its first.
     */
    @Test
    fun `the preview caps the body and takes the last message`() {
        // Five thousand characters of one message: over the 2_000 cap.
        val huge = "x".repeat(5_000)
        val detail = JSONObject(
            """
            {
              "request": {"messages": [
                {"role": "user", "content": "first message"},
                {"role": "user", "content": "$huge"}
              ]},
              "response": {"content": "done"}
            }
            """.trimIndent(),
        )
        val fields = RequestDetailSheet.detailFields(detail).toMap()
        val preview = fields[R.string.request_detail_preview] ?: error("no preview row")

        check(preview.length == 2_001) {
            "the cap must render 2_000 chars plus the ellipsis, got ${preview.length}"
        }
        check(preview.endsWith("…")) { "the cap must end with the ellipsis: …${preview.takeLast(4)}" }
        check(preview.startsWith("x")) { "the preview must carry the LAST message, not the first: ${preview.take(20)}" }
        check(!preview.contains("first message")) {
            "the preview must take the last message of the array: ${preview.take(40)}"
        }

        // Under the cap the body passes through whole: last message, then the
        // answer, joined by a blank line.
        val small = JSONObject(
            """
            {
              "request": {"messages": [
                {"role": "user", "content": "aaa"},
                {"role": "user", "content": "bbb"}
              ]},
              "response": {"content": "ccc"}
            }
            """.trimIndent(),
        )
        val smallPreview = RequestDetailSheet.detailFields(small).toMap()[R.string.request_detail_preview]
            ?: error("no preview row")
        check(smallPreview == "bbb\n\nccc") { "uncapped body is last message then answer: $smallPreview" }
    }
}