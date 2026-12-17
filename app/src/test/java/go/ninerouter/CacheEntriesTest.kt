package go.ninerouter.app

import android.view.View
import android.os.Looper
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import go.ninerouter.app.R
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Pins the parsing of the semantic-cache entry list and the shape of the
 * invalidate body - the two reads and the one write this app adds against
 * the gateway's cache routes.
 *
 * All fail silently: `hit_count` and `tokens_saved` are snake_case on this
 * route alone while every other route this client reads is camelCase, so a
 * parser written from the house habit reads 0 for both - the two numbers
 * that decide whether an entry is worth its slot. The fixtures are the
 * shapes the upstream handlers write
 * (`internal/handlers/dashboard/cache.go`,
 * `internal/semanticcache/types.go`), not an invented convenient one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CacheEntriesTest {

    private lateinit var app: android.content.Context
    private lateinit var server: ServerSocket
    private lateinit var executor: ExecutorService
    private var acceptLoop = true

    @Before
    fun startServer() {
        app = RuntimeEnvironment.getApplication()
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
    }

    @After
    fun stopServer() {
        acceptLoop = false
        server.close()
        executor.shutdownNow()
        // Leave the production defaults behind: these preferences are shared
        // with every other test class in this JVM.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    /** Answers every request — the delete and its re-read alike — with [reply]. */
    private fun serve(code: Int, reply: String) {
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    sock.getInputStream().bufferedReader().let { reader ->
                        while (true) if (reader.readLine().isNullOrEmpty()) break
                    }
                    val bytes = reply.toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 $code X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + bytes,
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
     * A delete body without the success key is not a deletion.
     *
     * The gateway answers `{"success":bool}` for the delete route; a body
     * that omits the key says nothing about the row, and the re-read after
     * the write is the authoritative repaint. The default was true, so an
     * operator read "Entry deleted" over a row that was still cached.
     */
    @Test
    fun `a delete body without the success key is not reported as deleted`() = runBlocking {
        // The delete's re-read is the same connection, answered with the same
        // keyless body: the card repaints from it and that read is the proof.
        serve(200, "{}")

        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.cache_card)
        val section = CacheSection(
            themedContext(),
            // Main.immediate, not the Unconfined scope the render tests use:
            // the delete's toast is painted on the thread the coroutine
            // resumes on, and the looper the poll below idles is that thread.
            CoroutineScope(Dispatchers.Main.immediate),
            card,
            DashboardApi(themedContext()),
        )
        val entry = CacheEntry(
            id = "e1",
            signature = "sig-1",
            model = "claude-sonnet-4",
            hitCount = 7,
            tokensSaved = 4200,
            createdAt = "2026-12-01T10:00:00Z",
            expiresAt = "2026-12-02T10:00:00Z",
        )

        section.deleteForTest(entry)

        // The delete runs on the section's own scope, so the toast is polled
        // for rather than assumed: the call returns before its coroutine does.
        val toast = org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
        val deadline = System.currentTimeMillis() + 5_000
        while (toast == null && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == null) Thread.sleep(5)
        }
        assertEquals(
            str(R.string.cache_delete_failed),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast().toString(),
        )
    }

    private fun str(id: Int): String = themedContext().getString(id)

    /**
     * `GET /api/cache/entries` answers `{"entries":[…],"pagination":{…}}`
     * (`cache.go` HandleGetCacheEntries), with the entry's fields written
     * snake_case by `semanticcache.EntryMeta`. A row's `id` and `signature`
     * are both optional at the store's discretion, and the delete route
     * takes either - so both halves of the identity are pinned, and the row
     * missing one is parsed rather than dropped.
     */
    @Test
    fun `entries parse with the gateway field names, id and signature halves`() {
        val payload = JSONObject(
            """
            {
              "entries": [
                {"id": "e1", "signature": "sig-1", "model": "claude-sonnet-4",
                 "hit_count": 7, "tokens_saved": 4200,
                 "created_at": "2026-12-01T10:00:00Z", "expires_at": "2026-12-02T10:00:00Z"},
                {"signature": "sig-2", "model": "gpt-5",
                 "hit_count": 0, "tokens_saved": 0,
                 "created_at": "2026-12-03T10:00:00Z", "expires_at": "2026-12-04T10:00:00Z"},
                {"id": "e3", "model": "glm-5",
                 "hit_count": 3, "tokens_saved": 900,
                 "created_at": "2026-12-05T10:00:00Z", "expires_at": "2026-12-06T10:00:00Z"}
              ],
              "pagination": {"page": 1, "limit": 20, "total": 3, "totalPages": 1}
            }
            """.trimIndent(),
        )

        val page = CacheEntriesPage.from(payload)

        assertEquals(3, page.entries.size)
        assertEquals(3, page.total)
        assertEquals(1, page.page)
        val first = page.entries[0]
        assertEquals("e1", first.id)
        assertEquals("sig-1", first.signature)
        assertEquals("claude-sonnet-4", first.model)
        assertEquals(7L, first.hitCount)
        assertEquals(4200L, first.tokensSaved)
        assertEquals("2026-12-01T10:00:00Z", first.createdAt)
        assertEquals("2026-12-02T10:00:00Z", first.expiresAt)
        // The store assigned a signature and no id: the delete route reads
        // ?signature= for exactly this row, so the key must be the signature.
        assertEquals("sig-2", page.entries[1].deleteKey)
        assertEquals("sig-2", page.entries[1].label)
        // And the mirror case: an id and no signature.
        assertEquals("e3", page.entries[2].deleteKey)
        assertEquals("e3", page.entries[2].label)
        // A row carrying both names itself to the delete route by its id.
        assertEquals("e1", first.deleteKey)
    }

    /**
     * A disabled semantic cache is the honest empty answer.
     *
     * `h.getSemanticCache()` falls back to a disabled cache when the wiring
     * is absent (`cache.go`), and the gateway answers a normal page for it.
     * The parser must read that as zero entries rather than as a failure,
     * and the pagination floor must not render "page 1 of 0" - the gateway
     * itself floors `ceil(total/limit)` at 1 for the same reason.
     */
    @Test
    fun `empty entries read as an empty page with totalPages floored at one`() {
        val page = CacheEntriesPage.from(
            JSONObject(
                """
                {"entries": [], "pagination": {"page": 1, "limit": 20, "total": 0, "totalPages": 1}}
                """.trimIndent(),
            ),
        )

        assertTrue(page.entries.isEmpty())
        assertEquals(0, page.total)
        assertEquals(1, page.totalPages)
        assertEquals(0L, page.tokensSaved)

        // A body without the pagination object at all still floors at one
        // page rather than dividing by zero into a "0 of 0" header.
        assertEquals(1, CacheEntriesPage.from(JSONObject("{}")).totalPages)
    }

    /**
     * `POST /api/cache/semantic/invalidate` answers 400 for a body with
     * neither `model` nor `prefix` (`cache.go` HandleInvalidateSemanticCache),
     * so the app refuses the same body locally instead of spending a round
     * trip. Both fields are trimmed, the gateway trims them too - and an
     * all-whitespace model would pass a naive emptiness check and hit the
     * gateway's 400 anyway.
     */
    @Test
    fun `invalidate body carries one trimmed filter and rejects the empty case`() {
        assertNull(invalidateBody("", ""))
        assertNull(invalidateBody("   ", "\t"))
        val modelOnly = invalidateBody(" claude-sonnet-4 ", "")
        assertEquals("claude-sonnet-4", modelOnly?.optString("model"))
        assertFalse(modelOnly!!.has("prefix"))
        val prefixOnly = invalidateBody("", " v1: ")
        assertEquals("v1:", prefixOnly?.optString("prefix"))
        assertFalse(prefixOnly!!.has("model"))
        // Both set: the gateway ANDs them, so the body keeps both.
        val both = invalidateBody("gpt-5", "v2:")
        assertEquals("gpt-5", both?.optString("model"))
        assertEquals("v2:", both?.optString("prefix"))
    }

    /**
     * One fixture response, painted through the real section and the real
     * card layout.
     *
     * A parser test alone cannot prove the card answers "which cached prompt
     * is stale": the rows are built in code, so the claim that matters is
     * that a parsed response paints one row per entry - signature, hits and
     * saved tokens - each carrying its delete, and that the empty gateway
     * answer says so instead of painting nothing. The fixture is the shape
     * the upstream handler writes, parsed by the same [CacheEntriesPage]
     * parser the network path uses.
     */
    @Test
    fun `cache rows render from a fixture response, each carrying its delete`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.cache_card)
        check(card != null) { "the cache card is missing from the home layout" }

        val page = CacheEntriesPage.from(
            JSONObject(
                """
                {
                  "entries": [
                    {"id": "e1", "signature": "sig-1", "model": "claude-sonnet-4",
                     "hit_count": 7, "tokens_saved": 4200,
                     "created_at": "2026-12-01T10:00:00Z", "expires_at": "2026-12-02T10:00:00Z"},
                    {"signature": "sig-2", "model": "gpt-5",
                     "hit_count": 0, "tokens_saved": 0,
                     "created_at": "2026-12-03T10:00:00Z", "expires_at": "2026-12-04T10:00:00Z"}
                  ],
                  "pagination": {"page": 1, "limit": 20, "total": 2, "totalPages": 1}
                }
                """.trimIndent(),
            ),
        )

        val section = CacheSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        section.render(page)

        val summary = card.findViewById<TextView>(R.id.cache_summary)
        check(summary.text.toString().contains("2")) { "summary must count the rows: ${summary.text}" }
        check(summary.text.toString().contains("4200")) { "summary must total saved tokens: ${summary.text}" }

        val list = card.findViewById<LinearLayout>(R.id.cache_list)
        check(list.childCount == page.entries.size) {
            "one row per entry; got ${list.childCount} for ${page.entries.size}"
        }
        // The row an operator scans for: the signature and its model, its
        // hits, and the tokens it has saved - the numbers that say whether
        // it is earning its slot, and the model the invalidate action takes.
        val first = list.getChildAt(0) as LinearLayout
        val firstText = (first.getChildAt(0) as TextView).text.toString()
        check(firstText.contains("sig-1")) { "first row identity: $firstText" }
        check(firstText.contains("claude-sonnet-4")) { "first row model: $firstText" }
        check(firstText.contains("7 hits")) { "first row hits: $firstText" }
        check(firstText.contains("4200 tokens saved")) { "first row tokens: $firstText" }
        // Every row carries its delete, including the signature-only one the
        // delete route reaches through ?signature=.
        check(first.childCount == 2) { "a row must offer its delete" }
        check((list.getChildAt(1) as LinearLayout).childCount == 2) {
            "a signature-only row is deletable too"
        }
        check(card.findViewById<TextView>(R.id.cache_empty).visibility == View.GONE) {
            "a card with entries must not claim it is empty"
        }
        check(card.findViewById<MaterialButton>(R.id.cache_invalidate).isEnabled) {
            "the invalidate action is offered while nothing runs"
        }

        // The disabled cache the gateway answers for unwired installs: an
        // empty list, said out loud.
        section.render(CacheEntriesPage.from(JSONObject("{\"entries\":[]}")))
        check(list.childCount == 0) { "the rows are cleared, not left stale" }
        check(card.findViewById<TextView>(R.id.cache_empty).visibility == View.VISIBLE) {
            "the honest empty answer must be shown"
        }
    }

    /**
     * The header names the page it is showing and the cache it came from.
     *
     * The card reads one page (CACHE_ENTRIES_LIMIT); the gateway's
     * `pagination.total` is the whole-cache count and was parsed and never
     * read, so a 240-entry cache reported through a 20-row page read as a
     * 20-entry cache. The Request Details card solves the same with its
     * "N of total" line; this is the cache card's.
     */
    @Test
    fun `the cache header names the page and the whole cache`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.cache_card)
        check(card != null) { "the cache card is missing from the home layout" }

        val page = CacheEntriesPage.from(
            JSONObject(
                """
                {
                  "entries": [
                    {"id": "e1", "signature": "sig-1", "model": "claude-sonnet-4",
                     "hit_count": 7, "tokens_saved": 4200,
                     "created_at": "2026-12-01T10:00:00Z", "expires_at": "2026-12-02T10:00:00Z"}
                  ],
                  "pagination": {"page": 1, "limit": 20, "total": 240, "totalPages": 12}
                }
                """.trimIndent(),
            ),
        )

        val section = CacheSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        section.render(page)

        val summary = card.findViewById<TextView>(R.id.cache_summary)
        check(summary.text.toString().contains("240")) { "summary must name the cache: ${summary.text}" }
        check(summary.text.toString().contains("1 of 240")) { "summary page-of-total: ${summary.text}" }
    }

    /**
     * A write's failed re-read must not take the card's only verb with it.
     *
     * Both write paths disable the invalidate button and re-read; only
     * `render` re-enabled it, so one failed follow-up read left the button
     * disabled for the rest of the visit — the card has no retry control,
     * and the screen being reopened was the only way back. The fixture
     * answers the DELETE, then refuses the re-read, which is the shape a
     * stopped gateway produces mid-visit.
     */
    @Test
    fun `a failed re-read leaves the invalidate verb enabled`() = runBlocking {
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
                    val code: Int
                    val reply: String
                    if (requestLine.startsWith("DELETE")) {
                        code = 200
                        reply = "{\"success\":true}"
                    } else {
                        code = 503
                        reply = "{\"error\":\"gateway down\"}"
                    }
                    val bytes = reply.toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 $code X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + bytes,
                    )
                }
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }

        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.cache_card)
        check(card != null) { "the cache card is missing from the home layout" }
        val section = CacheSection(
            themedContext(),
            CoroutineScope(Dispatchers.Main.immediate),
            card,
            DashboardApi(themedContext()),
        )
        val entry = CacheEntry(
            id = "e1",
            signature = "sig-1",
            model = "claude-sonnet-4",
            hitCount = 7,
            tokensSaved = 4200,
            createdAt = "2026-12-01T10:00:00Z",
            expiresAt = "2026-12-02T10:00:00Z",
        )

        section.deleteForTest(entry)

        // The write's toast lands before its re-read does, so the failure is
        // polled for rather than assumed: only then is the repaint complete.
        val error = card.findViewById<TextView>(R.id.cache_error)
        val deadline = System.currentTimeMillis() + 5_000
        while (error.visibility != View.VISIBLE && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        check(error.visibility == View.VISIBLE) { "the failed re-read must be reported" }
        val invalidate = card.findViewById<MaterialButton>(R.id.cache_invalidate)
        check(invalidate.isEnabled) {
            "a failed re-read must leave the invalidate verb enabled"
        }
    }

    /**
     * A re-read that throws must not take the card's only verb with it.
     *
     * [DashboardApi.cacheEntries] answers a `Result` for every transport
     * failure, but a client whose read itself throws — the crash path the
     * api's own doc hands to screens — escapes [CacheSection.start]'s
     * coroutine: neither [CacheSection.render] nor [CacheSection.renderError]
     * runs, and the invalidate button the write disabled stays dead for the
     * rest of the visit. The delete's write answers through the real client
     * (unreachable, a `Result`), so the throw lands exactly where a live
     * gateway's re-read crash would.
     */
    @Test
    fun `a throwing re-read leaves the verb usable`() = runBlocking {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.cache_card)
        check(card != null) { "the cache card is missing from the home layout" }
        val section = CacheSection(
            themedContext(),
            // Main.immediate, as in the refused re-read above: the write's
            // toast and the verb's fate land on the looper the poll idles.
            CoroutineScope(Dispatchers.Main.immediate),
            card,
            ThrowingEntriesApi(themedContext()),
        )
        val entry = CacheEntry(
            id = "e1",
            signature = "sig-1",
            model = "claude-sonnet-4",
            hitCount = 7,
            tokensSaved = 4200,
            createdAt = "2026-12-01T10:00:00Z",
            expiresAt = "2026-12-02T10:00:00Z",
        )

        section.deleteForTest(entry)

        // The write's toast lands before its re-read throws, so the verb's
        // fate is polled for rather than assumed: only then is the write
        // coroutine complete and the crash delivered.
        val invalidate = card.findViewById<MaterialButton>(R.id.cache_invalidate)
        val deadline = System.currentTimeMillis() + 5_000
        while (org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == null &&
            System.currentTimeMillis() < deadline
        ) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        check(org.robolectric.shadows.ShadowToast.getTextOfLatestToast() != null) {
            "the write itself must have reported before the re-read crashed"
        }
        val deadline2 = System.currentTimeMillis() + 5_000
        while (!invalidate.isEnabled && System.currentTimeMillis() < deadline2) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        check(invalidate.isEnabled) {
            "a throwing re-read must leave the invalidate verb usable"
        }
    }

    /** An api whose entries read throws - the crash the write path must survive. */
    private class ThrowingEntriesApi(context: android.content.Context) : DashboardApi(context) {
        override suspend fun cacheEntries(page: Int, limit: Int, model: String?): ApiClient.Result =
            throw IllegalStateException("the re-read blew up")
    }

    /**
     * A tap of Invalidate with an empty model box is answered, not ignored.
     *
     * The gateway itself refuses a blank invalidate with
     * `Refused(400, "model or prefix is required")`
     * (`cache.go` HandleInvalidateSemanticCache), but the card used to return
     * before the call with no toast, hint or error line: an operator tapped a
     * live button and nothing happened. The modelled refusal is now said out
     * loud from the app's own string.
     */
    @Test
    fun `an empty model box says why the invalidate did nothing`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.cache_card)
        check(card != null) { "the cache card is missing from the home layout" }
        val section = CacheSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        check(card.findViewById<EditText>(R.id.cache_model).text.toString().isEmpty()) {
            "the fixture box must start empty"
        }

        card.findViewById<MaterialButton>(R.id.cache_invalidate).performClick()

        val toast = org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
        check(toast?.toString() == str(R.string.cache_invalidate_needs_model)) {
            "the empty tap must name the missing model: $toast"
        }
    }

    /**
     * The model field's own action key invalidates, the way the button
     * beside it does.
     *
     * `fragment_home.xml` declares `imeOptions=actionDone` on `cache_model`
     * while only `cache_invalidate` was wired, so the key the field asks for
     * was dead: an operator who typed a model and pressed the keyboard's
     * Done watched nothing happen, which reads as a broken field. The
     * invalidate the button sends must also go out from the action key.
     */
    @Test
    fun `the action key invalidates the model`() = runBlocking {
        // The listener records the request lines it saw, so the proof is the
        // POST itself and not a repaint either path could produce.
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    val requestLine = sock.getInputStream().bufferedReader().let { reader ->
                        val line = reader.readLine() ?: ""
                        while (true) if (reader.readLine().isNullOrEmpty()) break
                        line
                    }
                    requests.add(requestLine)
                    val code = 200
                    val reply =
                        if (requestLine.startsWith("POST")) {
                            "{\"success\":true}"
                        } else {
                            "{\"entries\":[],\"pagination\":{\"page\":1,\"limit\":20,\"total\":0,\"totalPages\":1}}"
                        }
                    val bytes = reply.toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 $code X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + bytes,
                    )
                }
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }

        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.cache_card)
        check(card != null) { "the cache card is missing from the home layout" }
        CacheSection(
            themedContext(),
            // Main.immediate, so the write's toast and repaint land on the
            // looper the poll below idles.
            CoroutineScope(Dispatchers.Main.immediate),
            card,
            DashboardApi(themedContext()),
        )
        val model = card.findViewById<EditText>(R.id.cache_model)
        model.setText("claude-sonnet-4")
        model.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)

        val deadline = System.currentTimeMillis() + 5_000
        while (requests.none { it.startsWith("POST") } && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue(
            "the action key must send the invalidate the button sends; saw ${requests.toList()}",
            requests.any { it.contains("/api/cache/semantic/invalidate") },
        )
    }

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )
}