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
            DashboardApi(ApiClient(themedContext())),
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
}