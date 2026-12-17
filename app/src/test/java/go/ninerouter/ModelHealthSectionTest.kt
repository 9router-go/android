package go.ninerouter.app

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.button.MaterialButton
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import go.ninerouter.app.R
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The model-health card's rows, proven from a fixture response.
 *
 * A layout assertion alone cannot prove the card answers "what is being held
 * back": the rows are built in code from the gateway's payload, so the claim
 * that matters is that a parsed `/api/model-breakers` response paints the
 * cooling pair first, with its wait, and the closed pair with no action. The
 * fixture is the shape the upstream handler writes, parsed by the same
 * [ModelBreakerRow]/[ModelHealth] parsers the production path uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelHealthSectionTest {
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

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    @Test
    fun `breaker rows render from a fixture response, blocking ones carrying the reset`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.model_health_card)
        check(card != null) { "the model health card is missing from the home layout" }

        // The same parsers the network path calls, on the same fixtures
        // DashboardUsageApiTest pins for the wire shape.
        val health = ModelHealth.from(
            JSONObject(
                """
                {
                  "config": {"enabled": true},
                  "failures": {"claude/claude-opus-4": 2, "glm/glm-5": 3}
                }
                """.trimIndent(),
            ),
        )
        val rows = ModelBreakerRow.listFrom(
            JSONObject(
                """
                {
                  "models": [
                    {"provider":"claude","model":"claude-opus-4","state":"cooling","failures":2,"cooldowns":1,"retryAfterMs":4200},
                    {"provider":"glm","model":"glm-5","state":"disabled","failures":3,"cooldowns":2,"retryAfterMs":0},
                    {"provider":"openai","model":"gpt-5","state":"closed","failures":0,"cooldowns":0,"retryAfterMs":0}
                  ]
                }
                """.trimIndent(),
            ).optJSONArray("models"),
        )

        val section = ModelHealthSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        section.render(health, rows)

        val summary = card.findViewById<TextView>(R.id.model_health_summary)
        check(summary.text.toString().contains("on")) {
            "the loop is enabled; the summary must say so"
        }

        val list = card.findViewById<LinearLayout>(R.id.model_health_list)
        check(list.childCount == rows.size) {
            "one row per breaker; got ${list.childCount} for ${rows.size}"
        }
        // Gateway order is kept: the cooling pair is on top, where an operator
        // looking for what is refusing to work finds it.
        val first = list.getChildAt(0) as LinearLayout
        val firstText = (first.getChildAt(0) as TextView).text.toString()
        check(firstText.contains("claude/claude-opus-4")) { "first row: $firstText" }
        check(firstText.contains("cooling")) { "first row state: $firstText" }
        check(firstText.contains("retry in 5s")) { "first row wait: $firstText" }
        check(firstText.contains("2 failures")) { "first row failures: $firstText" }
        // A blocking row carries the reset; the closed one does not.
        check(first.childCount == 2) { "a cooling row must offer the reset" }
        val closed = list.getChildAt(2) as LinearLayout
        check(closed.childCount == 1) { "a closed breaker needs no action" }

        // The global reset appears only while something is actually blocking.
        val resetAll = card.findViewById<View>(R.id.model_health_reset_all)
        check(resetAll.visibility == View.VISIBLE) { "a blocking row opens the global reset" }

        // Nothing blocking: the empty line shows and the global reset hides.
        section.render(health, emptyList())
        check(resetAll.visibility == View.GONE) { "no blocker, no global reset" }
        check(card.findViewById<TextView>(R.id.model_health_empty).visibility == View.VISIBLE) {
            "an all-healthy card must say so"
        }
    }

    @Test
    fun `a reset that throws still allows a second reset`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.model_health_card)
        check(card != null) { "the model health card is missing from the home layout" }

        val rows = ModelBreakerRow.listFrom(
            JSONObject(
                """
                {
                  "models": [
                    {"provider":"claude","model":"claude-opus-4","state":"cooling","failures":2,"cooldowns":1,"retryAfterMs":4200}
                  ]
                }
                """.trimIndent(),
            ).optJSONArray("models"),
        )
        val health = ModelHealth.from(JSONObject("""{"config":{"enabled":true},"failures":{}}"""))

        val api = ThrowingResetApi(themedContext())
        // A SupervisorJob with a swallowing handler: the crash path under test,
        // where the coroutine must complete (and clear busy) nonetheless.
        val settled = CountDownLatch(1)
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Unconfined +
                CoroutineExceptionHandler { _, _ -> settled.countDown() },
        )
        val section = ModelHealthSection(themedContext(), scope, card, api)
        section.render(health, rows)

        val first = card.findViewById<LinearLayout>(R.id.model_health_list)
            .getChildAt(0) as LinearLayout
        val resetButton = first.getChildAt(1) as MaterialButton
        check(resetButton != null) { "a cooling row must offer the reset" }

        resetButton.performClick()
        assertTrue("the first reset must reach the api", api.first.await(2, TimeUnit.SECONDS))
        assertTrue("the failed coroutine must settle", settled.await(2, TimeUnit.SECONDS))

        // The busy flag cleared in a finally, so this click launches again;
        // without it the row would silently swallow every later reset.
        resetButton.performClick()
        assertTrue(
            "a throw must not leave the card busy: the second reset never reached the api",
            api.second.await(2, TimeUnit.SECONDS),
        )
        assertEquals(2, api.resets.get())
    }

    /**
     * While the two reads are in flight the card must say so.
     *
     * The summary is the only loading surface this card has - the siblings
     * (CacheSection, CompressionSection, RequestDetailsSection) each paint a
     * loading line at start - so start() paints it before the read and render
     * restores the loop's own line. On the old code the summary keeps whatever
     * it had (here: nothing at all, on a card just opened), and a slow gateway
     * reads as a dead card.
     */
    @Test
    fun `the card says it is reading`() {
        serveSlow(400)

        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.model_health_card)
        check(card != null) { "the model health card is missing from the home layout" }
        val summary = card.findViewById<TextView>(R.id.model_health_summary)

        // A swallowing handler: a slow listener answered late or not at all
        // must not turn into an uncaught crash racing the test's own verdict.
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Unconfined +
                CoroutineExceptionHandler { _, _ -> },
        )
        val section = ModelHealthSection(
            themedContext(),
            scope,
            card,
            DashboardApi(themedContext()),
        )
        section.start()

        // The read is still in flight (each route stalls 400 ms): the card
        // must name the read, not keep its stale or empty summary.
        assertEquals("Reading model health…", summary.text.toString())

        // The answer lands and render restores the loop's own line.
        val settled = "Model health loop: on"
        var seen = false
        repeat(100) {
            if (summary.text.toString() == settled) {
                seen = true
                return@repeat
            }
            Thread.sleep(50)
        }
        assertTrue("the read must land and restore the summary", seen)
        assertEquals(settled, summary.text.toString())
    }

    /**
     * A gateway that refuses the breaker read must not read as a clean one.
     *
     * [DashboardApi.modelBreakers] used to map every failure to `emptyList`,
     * so a 500 (a stale token reads the same way) painted the healthy empty
     * state - "no breaker has tripped" over a gateway that never answered.
     * The card must show the gateway's refusal instead.
     */
    @Test
    fun `a refused breaker read is not reported as an empty registry`() {
        serve(
            mapOf(
                "/api/models/health" to Pair(200, """{"config":{"enabled":true},"failures":{}}"""),
                "/api/model-breakers" to Pair(500, """{"error":"token expired"}"""),
            ),
        )

        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.model_health_card)
        check(card != null) { "the model health card is missing from the home layout" }

        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Unconfined +
                CoroutineExceptionHandler { _, _ -> },
        )
        val section = ModelHealthSection(
            themedContext(),
            scope,
            card,
            DashboardApi(themedContext()),
        )
        section.start()

        // Poll until the read has landed: on the fixed code the error line is
        // up, and on the old code the healthy empty state is.
        val empty = card.findViewById<TextView>(R.id.model_health_empty)
        repeat(100) {
            if (empty.visibility != View.VISIBLE) return@repeat
            Thread.sleep(50)
        }
        check(empty.visibility != View.VISIBLE) {
            "a refused read painted the healthy empty state: ${empty.text}"
        }
        val resetAll = card.findViewById<View>(R.id.model_health_reset_all)
        check(resetAll.visibility == View.GONE) { "a refused read offers no reset" }
        val summary = card.findViewById<TextView>(R.id.model_health_summary)
        val error = errorTextOf(card)
        check("token expired" in error) {
            "the gateway's own reason must be named; error line read \"$error\", summary \"${
            summary.text
            }\""
        }
    }

    private fun errorTextOf(card: View): String =
        card.findViewById<TextView>(R.id.model_health_error)?.text?.toString().orEmpty()

    /**
     * Answers every request from [routes]: a status code per path, with the
     * health route answered a working loop so only the breaker read's answer
     * is under test.
     */
    private fun serve(routes: Map<String, Pair<Int, String>>) {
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
                    val path = requestLine.split(" ").getOrNull(1).orEmpty()
                    val (code, body) = routes.entries.firstOrNull { path.startsWith(it.key) }
                        ?.value ?: Pair(200, "{}")
                    sock.getOutputStream().write(
                        ("HTTP/1.1 $code X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${body.toByteArray().size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + body.toByteArray(),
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
     * Answers every request with a stall first, so start()'s read is verifiably
     * in flight when the test looks at the summary. Routes per path: the health
     * read gets an enabled loop, the breakers read an empty list.
     */
    private fun serveSlow(delayMs: Long) {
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
                    Thread.sleep(delayMs)
                    val body = if (requestLine.contains("/api/models/health")) {
                        """{"config":{"enabled":true},"failures":{}}"""
                    } else {
                        """{"models":[]}"""
                    }.toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 200 X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${body.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + body,
                    )
                }
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
    }

    /** A gateway whose reset throws — the crash path the busy flag survives. */
    private class ThrowingResetApi(context: Context) : DashboardApi(context) {
        val resets = AtomicInteger()
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)

        override suspend fun resetModelBreaker(
            provider: String,
            model: String,
        ): ApiClient.Result {
            when (resets.incrementAndGet()) {
                1 -> first.countDown()
                2 -> second.countDown()
            }
            throw IllegalStateException("reset exploded")
        }
    }

    /**
     * A refused health read is not a verdict that the loop is off.
     *
     * [DashboardApi.modelHealth] used to answer every failure with
     * `ModelHealth.empty()` - `enabled = false` - and this card had no branch
     * for a read that did not answer, so a 401 painted "Model health loop:"
     * "off" over an empty list that read as "no breaker has tripped": two
     * claims the gateway never made. The read now carries its own result and
     * the card paints the gateway's reason instead.
     */
    @Test
    fun `a refused health read is not a verdict that the loop is off`() {
        serve(
            mapOf(
                "/api/models/health" to Pair(401, """{"error":"unauthorized"}"""),
                "/api/model-breakers" to Pair(200, """{"models":[]}"""),
            ),
        )

        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val card = view.findViewById<View>(R.id.model_health_card)
        check(card != null) { "the model health card is missing from the home layout" }
        val summary = card.findViewById<TextView>(R.id.model_health_summary)
        val error = card.findViewById<TextView>(R.id.model_health_error)
        val empty = card.findViewById<TextView>(R.id.model_health_empty)
        val resetAll = card.findViewById<View>(R.id.model_health_reset_all)

        // A swallowing handler: the refused read must settle into the error
        // line rather than throw into a racing uncaught exception.
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Unconfined +
                CoroutineExceptionHandler { _, _ -> },
        )
        val section = ModelHealthSection(
            themedContext(),
            scope,
            card,
            DashboardApi(themedContext()),
        )
        section.start()

        var painted = false
        repeat(100) {
            if (error.visibility == View.VISIBLE) {
                painted = true
                return@repeat
            }
            Thread.sleep(50)
        }
        assertTrue("a refused read must paint an error line", painted)

        // The gateway's own reason, not this app's guess at one: a 401 arrives
        // as Result.Unauthorized, which reasonOf names.
        assertEquals(
            themedContext().getString(R.string.model_health_error, "unauthorized"),
            error.text.toString(),
        )
        // Both claims are gone: no "loop: off", and no "no breaker has tripped".
        assertEquals("", summary.text.toString())
        assertEquals(View.GONE, empty.visibility)
        assertEquals(View.GONE, resetAll.visibility)
    }
}