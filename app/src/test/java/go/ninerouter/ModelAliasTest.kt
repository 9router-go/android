package go.ninerouter.app

import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pins the model-alias surface: the map `GET /api/models/alias` answers, the
 * pair `PUT /api/models/alias` writes, the alias
 * `DELETE /api/models/alias?alias=` drops, and the rows the Settings card
 * paints from them.
 *
 * The fixtures are the shapes the upstream handlers write
 * (`internal/handlers/dashboard/models.go:530-585`), not an invented
 * convenient one. Every one of these fails silently: a field named
 * differently here parses as no map at all and the card reads "no alias is
 * set" over a gateway carrying a dozen — which is exactly the "model not
 * found" the operator opened the card to explain.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelAliasTest {

    /**
     * `GET /api/models/alias` answers `{"aliases":{alias:model}}`: the alias
     * is the key a client sends and the model is what it resolves to. Reading
     * the pair the other way round would map every name to the wrong model.
     */
    @Test
    fun `the alias map reads alias keys and model values`() {
        val payload = JSONObject(
            """
            {
              "aliases": {
                "fast": "gpt-4o-mini",
                "house": "claude-sonnet-4-5",
                "cheap": "gemini-2.5-flash"
              }
            }
            """.trimIndent(),
        )

        val rows = modelAliasRows(payload)

        assertEquals(3, rows.size)
        // Alias order, which is the wire order: Go marshals a map with its
        // keys sorted, and a screen that reorders them reads as a different
        // list from the one the dashboard shows.
        assertEquals(listOf("cheap", "fast", "house"), rows.map { it.alias })
        assertEquals("gemini-2.5-flash", rows.first { it.alias == "cheap" }.model)
        assertEquals("gpt-4o-mini", rows.first { it.alias == "fast" }.model)
        assertEquals("claude-sonnet-4-5", rows.first { it.alias == "house" }.model)
    }

    /**
     * A gateway carrying no alias answers the envelope with an empty map, and
     * a body that lost the key must read the same way rather than throw:
     * both are "no alias is set", which is a state an operator can be in, and
     * a throw would leave the card blank with no explanation.
     */
    @Test
    fun `an empty alias map and an absent one both read as no aliases`() {
        assertEquals(emptyList<ModelAliasRow>(), modelAliasRows(JSONObject("""{"aliases":{}}""")))
        assertEquals(emptyList<ModelAliasRow>(), modelAliasRows(JSONObject("{}")))
        // A blank either half is a pair the gateway cannot resolve: the alias
        // is matched by exact key, so nothing can ever call it, and a blank
        // model is a name that resolves to nothing.
        assertEquals(
            listOf(ModelAliasRow("ok", "gpt-4o")),
            modelAliasRows(
                JSONObject("""{"aliases":{"":"gpt-4o","blank-model":"","ok":"gpt-4o"}}"""),
            ),
        )
    }

    /**
     * `PUT /api/models/alias` answers 400 for a body missing `model` or
     * `alias` (`models.go` HandleSetModelAlias), so the app refuses the same
     * body instead of spending a round trip. Both halves are trimmed: the
     * alias is the gateway's own KV key, and an all-whitespace one would
     * store a mapping no client can name.
     */
    @Test
    fun `the set body rejects the blank halves the gateway 400s on`() {
        assertNull(setAliasBody("", ""))
        assertNull(setAliasBody("   ", "\t"))
        assertNull(setAliasBody("gpt-4o", ""))
        assertNull(setAliasBody("", "fast"))
        val body = setAliasBody("  gpt-4o ", " fast\t")
        assertEquals("gpt-4o", body?.optString("model"))
        assertEquals("fast", body?.optString("alias"))
    }

    /**
     * `DELETE /api/models/alias` reads the alias off the query
     * (`models.go` HandleDeleteModelAlias), so the alias is percent-encoded:
     * a house name carrying `?`, `&` or `=` would end the query at the first
     * one and drop a different key - or none.
     */
    @Test
    fun `the delete url percent-encodes the alias`() {
        assertEquals("/api/models/alias?alias=fast", deleteAliasUrl("fast"))
        assertEquals("/api/models/alias?alias=my%20alias", deleteAliasUrl("my alias"))
        assertEquals("/api/models/alias?alias=a%2Fb%3Fc%26d%3De", deleteAliasUrl("a/b?c&d=e"))
        // Trimmed, because a trailing space is never part of the stored key.
        assertEquals("/api/models/alias?alias=fast", deleteAliasUrl("  fast  "))
    }

    /** The three routes are the gateway's own spellings (`router.go:516-520`). */
    @Test
    fun `the alias routes are the gateway's own spellings`() {
        assertEquals("/api/models/alias", DashboardApi.PATH_MODEL_ALIAS)
    }

    /**
     * One fixture response, painted through the real section and the real
     * card layout.
     *
     * A parser test alone cannot prove the card answers "which name resolves
     * to which model": the rows are built in code, so the claim that matters
     * is that a parsed answer paints one row per pair with the remove on it,
     * that an empty map says so instead of showing a blank list, and that a
     * refused read shows the gateway's reason rather than "no aliases".
     */
    @Test
    fun `the alias rows render from a fixture response`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_settings, null)
        val card = view.findViewById<View>(R.id.model_alias_card)
        check(card != null) { "the model alias card is missing from the settings layout" }

        val section = ModelAliasSection(
            themedContext(),
            CoroutineScope(Dispatchers.Unconfined),
            card,
            DashboardApi(themedContext()),
        )
        section.render(
            modelAliasRows(
                JSONObject("""{"aliases":{"fast":"gpt-4o-mini","house":"claude-sonnet-4-5"}}"""),
            ),
        )

        val summary = card.findViewById<TextView>(R.id.model_alias_summary)
        check(summary.text.toString().contains("2")) { "summary: ${summary.text}" }

        val list = card.findViewById<LinearLayout>(R.id.model_alias_list)
        check(list.childCount == 2) { "one row per pair; got ${list.childCount}" }
        val first = list.getChildAt(0) as LinearLayout
        val firstText = (first.getChildAt(0) as TextView).text.toString()
        check(firstText.contains("fast")) { "first row alias: $firstText" }
        check(firstText.contains("gpt-4o-mini")) { "first row model: $firstText" }
        // Every row carries the remove, and the add sits enabled while no
        // write is running.
        check(first.childCount == 2) { "a row must offer the remove" }
        check(card.findViewById<MaterialButton>(R.id.button_model_alias_add).isEnabled) {
            "the add button is inert before any write"
        }
        check(card.findViewById<TextView>(R.id.model_alias_empty).visibility == View.GONE) {
            "a map with rows must not show the empty line"
        }

        // An empty map is its own answer, not a blank card.
        section.render(emptyList())
        check(list.childCount == 0) { "no rows for an empty map" }
        check(card.findViewById<TextView>(R.id.model_alias_empty).visibility == View.VISIBLE) {
            "an empty map must say so"
        }

        // A refused read carries the gateway's reason, and the add stays
        // usable: the write does not depend on the read.
        section.renderError("unauthorized")
        val error = card.findViewById<TextView>(R.id.model_alias_error)
        check(error.visibility == View.VISIBLE) { "a refused read must show" }
        check(error.text.toString().contains("unauthorized")) { "error: ${error.text}" }
        check(card.findViewById<MaterialButton>(R.id.button_model_alias_add).isEnabled) {
            "a failed read must not disarm the writes"
        }
    }

    /** Both write controls exist and start enabled: the guard disables them, it does not hide them. */
    @Test
    fun `the add field and button are the card's write pair`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_settings, null)
        val card = view.findViewById<View>(R.id.model_alias_card)
        check(card != null) { "the model alias card is missing from the settings layout" }
        val alias = card.findViewById<EditText>(R.id.model_alias_alias)
        val model = card.findViewById<EditText>(R.id.model_alias_model)
        val add = card.findViewById<MaterialButton>(R.id.button_model_alias_add)
        // Both fields start blank and the verb starts enabled: the guard
        // disables it while a write runs, it does not hide it.
        assertTrue(alias.text.isNullOrEmpty())
        assertTrue(model.text.isNullOrEmpty())
        assertTrue(add.isEnabled)
    }

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )
}