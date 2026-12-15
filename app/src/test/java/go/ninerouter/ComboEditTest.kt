package go.ninerouter.app

import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.textfield.TextInputEditText
import go.ninerouter.app.R
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

/**
 * The combo card's edit half: the rename the combos card was missing, its
 * wire contract, and what the row and the re-read do around it.
 *
 * The combos card could list, create and delete. The gateway's update route
 * (`PUT /api/combos/{id}`, `internal/handlers/router.go`) was registered and
 * uncalled, so renaming a combo — the one edit an operator makes most — meant
 * opening the dashboard. The fixtures here are the shapes that handler reads,
 * not an invented convenient one.
 *
 * The row assertions run against a fragment attached to a host activity with
 * its own listeners installed, for the same reason the key card's do: a claim
 * about an affordance that exists in a layout says nothing about which verb a
 * tap fires, and a rename that fired a delete would be the one mistake on this
 * card an operator cannot undo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ComboEditTest {

    // ── the wire contract ───────────────────────────────────────────────

    /**
     * The update route, pinned.
     *
     * The gateway registers `PUT /api/combos/{id}` for the edit
     * (`internal/handlers/router.go`, `dashH.HandleUpdateCombo`). The row's
     * own path is what decides which combo is renamed: a call to the
     * collection route would POST a *new* combo instead of renaming the one
     * that was tapped, which answers 200 and leaves the operator looking at
     * two combos, one of them still wrongly named.
     */
    @Test
    fun `updateComboUrl is the row's own route, not the collection's`() {
        assertEquals("/api/combos/cmb-1", DashboardApi.updateComboUrl("cmb-1"))
        assertEquals("/api/combos/auto-free-tier", DashboardApi.updateComboUrl("auto-free-tier"))
        assertTrue(
            "the update must not reach for the collection route",
            DashboardApi.updateComboUrl("cmb-1") != "/api/combos",
        )
    }

    /**
     * The rename body is the name and nothing else.
     *
     * `HandleUpdateCombo` is a partial PUT: a field the body omits is left
     * exactly as stored, and a field it sends empty is *also* left alone — an
     * empty `strategy` reads as "unchanged", an absent one as "unchanged", but
     * an empty `models` array is not the same as an absent one on every field.
     * Sending `{"name":...,"strategy":"","models":[]}` to be thorough would
     * blank the combo the dashboard's rules editor configured, and the rename
     * would silently drop every model out of the group. So the body carries
     * the one key the operator typed.
     */
    @Test
    fun `a rename sends the name and no other field`() {
        val body = DashboardApi.renameComboBody("fast-coding")

        assertEquals("fast-coding", body.optString("name"))
        assertEquals(1, body.length())
        assertFalse(body.has("kind"))
        assertFalse(body.has("models"))
        assertFalse(body.has("strategy"))
        assertFalse(body.has("matchRules"))
        assertFalse(body.has("customPrompt"))
    }

    /**
     * A blank name is refused before the call, not sent.
     *
     * The gateway reads a blank `name` as "leave the name alone" and answers
     * 200, so sending one is a rename that changes nothing and reports
     * success. The body still builds — the refusal is the screen's, in words.
     */
    @Test
    fun `the blank-name body is the one the gateway would read as unchanged`() {
        assertTrue(DashboardApi.renameComboBody("").optString("name").isEmpty())
    }

    // ── the row ────────────────────────────────────────────────────────

    /** A string from the app's resources, the way the fragment resolves one. */
    private fun str(id: Int): String = RuntimeEnvironment.getApplication().getString(id)

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /**
     * Attaches [HomeFragment] to a host activity the way the app does, so its
     * view exists and its listeners are the ones production installs.
     */
    private fun <T> withHome(body: (View, HomeFragment) -> T): T {
        // The fragment's load stack runs through ApiClient, whose base URL
        // comes from GatewayConfig. Unpinned it is 127.0.0.1:20130 - the
        // developer's own gateway - so the suite would paint production keys
        // and usage into a test, or take the connection-refused path in CI.
        // Pin it, and prove the pin landed, before the attach.
        val deadPort = pinGatewayToDeadLoopbackPort()
        assertEquals(
            "GatewayConfig must hold the dead port before the fragment attaches",
            deadPort,
            pinnedGatewayPort(),
        )
        val controller: ActivityController<androidx.fragment.app.FragmentActivity> =
            Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java).setup()
        val fragment = HomeFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "home")
            .commitNowAllowingStateLoss()
        val root = fragment.requireView()
        val result = body(root, fragment)
        controller.pause().stop().destroy()
        return result
    }

    /** One combo row, the shape the gateway's list route answers with. */
    private fun aCombo(id: String, name: String) = ComboEntry(
        id = id,
        name = name,
        strategy = "fallback",
        modelCount = 2,
    )

    /** The affordance of one row named by its content description. */
    private fun affordance(row: View, description: String): View {
        val layout = row as LinearLayout
        val found = (0 until layout.childCount)
            .map { layout.getChildAt(it) }
            .firstOrNull { it.contentDescription == description }
        return checkNotNull(found) { "the row has no affordance described \"$description\"" }
    }

    /** The row's value line: the strategy and model count the gateway reported. */
    private fun valueLine(row: View): String =
        ((row as LinearLayout).getChildAt(1) as TextView).text.toString()

    /** The row's name label. */
    private fun labelOf(row: View): String =
        ((row as LinearLayout).getChildAt(0) as TextView).text.toString()

    /**
     * Every row carries the rename affordance beside its delete.
     *
     * A layout-level check that ids exist says nothing about which verb a tap
     * fires, and a row whose rename fired a delete would be the one mistake on
     * this card an operator cannot undo.
     */
    @Test
    fun `a combo row carries the rename affordance beside its delete`() {
        withHome { root, fragment ->
            fragment.renderCombosForTest(listOf(aCombo("cmb-1", "coding"), aCombo("cmb-2", "vision")))

            val list = root.findViewById<LinearLayout>(R.id.combos_list)
            assertEquals(2, list.childCount)
            (0 until list.childCount).forEach { index ->
                val row = list.getChildAt(index)
                checkNotNull(affordance(row, str(R.string.combos_edit))) {
                    "the combos row ${list.getChildAt(index)} is missing its rename affordance"
                }
                checkNotNull(affordance(row, str(R.string.combos_delete))) {
                    "the combos row is missing its delete affordance"
                }
                assertTrue(affordance(row, str(R.string.combos_edit)).isEnabled)
                assertTrue(affordance(row, str(R.string.combos_delete)).isEnabled)
            }
            // The row still reads the strategy and the model count the gateway
            // answered with, so the rename did not cost the row its content.
            assertEquals("fallback · 2 models", valueLine(list.getChildAt(0)))
            assertEquals("coding", labelOf(list.getChildAt(0)))
        }
    }

    /**
     * The rename affordance asks for that row's own name.
     *
     * The dialog is prefilled with the combo's current name: renaming is an
     * edit of one field, and an empty box asks the operator to retype a name
     * the gateway already holds. It is also what proves the tap is wired to the
     * row it sits on rather than to whatever combo was drawn last.
     */
    @Test
    fun `the rename affordance opens a dialog carrying the combo's own name`() {
        withHome { root, fragment ->
            fragment.renderCombosForTest(listOf(aCombo("cmb-1", "coding"), aCombo("cmb-2", "vision")))
            val row = root.findViewById<LinearLayout>(R.id.combos_list).getChildAt(1)
            affordance(row, str(R.string.combos_edit)).performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()

            val dialog = checkNotNull(ShadowAlertDialog.getLatestDialog()) {
                "the rename affordance fired without asking for a name"
            }
            val input = dialog.findViewById<TextInputEditText>(R.id.combo_name_input)
            assertEquals("vision", input?.text?.toString())
        }
    }

    /**
     * A row whose rename is in flight says so, and holds its verbs.
     *
     * The write is one request away and the gateway can take seconds, so the
     * row draws its own loading sentence and disables both affordances: a
     * second tap mid-write would race two renames against each other, and the
     * one that lands last wins a name the operator already replaced.
     */
    @Test
    fun `a row mid-rename shows its loading state and holds its verbs`() {
        withHome { root, fragment ->
            fragment.renderCombosForTest(listOf(aCombo("cmb-1", "coding")), savingId = "cmb-1")

            val row = root.findViewById<LinearLayout>(R.id.combos_list).getChildAt(0)
            assertEquals(str(R.string.combos_row_saving), valueLine(row))
            assertFalse(affordance(row, str(R.string.combos_edit)).isEnabled)
            assertFalse(affordance(row, str(R.string.combos_delete)).isEnabled)
        }
    }

    // ── the re-read ────────────────────────────────────────────────────

    /**
     * Both outcomes of a combo write re-read the list.
     *
     * The row the gateway answers with is the only authoritative one — its
     * model count is derived, its id was minted server-side — so a re-read
     * follows success *and* refusal: a refused rename leaves the old row on
     * screen, and the only way the card can show that is to ask the gateway
     * again. This is the path the delete already took, and the rename and the
     * create share it.
     */
    @Test
    fun `a combo write re-reads the list on success and on refusal`() {
        withHome { _, fragment ->
            var reads = 0
            val reload: () -> Unit = { reads++ }

            fragment.reportComboWrite(
                ApiClient.Result.Ok(JSONObject("""{"status":"ok","id":"cmb-1"}""")),
                R.string.combos_renamed,
                R.string.combos_rename_failed,
                reload,
            )
            assertEquals("an accepted rename re-reads the list", 1, reads)

            fragment.reportComboWrite(
                ApiClient.Result.Refused(404, "combo not found"),
                R.string.combos_renamed,
                R.string.combos_rename_failed,
                reload,
            )
            assertEquals("a refused rename re-reads the list too", 2, reads)

            // The refusal is reported in its own words, not as the success
            // sentence: an operator who reads "Combo renamed" over a 404 goes
            // looking for a rename that never happened.
            assertEquals(
                str(R.string.combos_rename_failed),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast().toString(),
            )
        }
    }
}