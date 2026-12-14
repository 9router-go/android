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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import go.ninerouter.app.R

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
}