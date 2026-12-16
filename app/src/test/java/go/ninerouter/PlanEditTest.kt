package go.ninerouter.app

import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.textfield.TextInputEditText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import go.ninerouter.app.R

/**
 * The plan edit path, proven over the shapes the gateway actually writes.
 *
 * The two routes this exercises were registered with no caller
 * (`internal/handlers/router.go`, `/api/plans/{id}` and `/api/plans/{id}/keys`
 * — `internal/handlers/dashboard/plans.go`, `HandleGetPlan`, `HandleUpdatePlan`,
 * `HandlePlanKeys`). Both fail the way a wrong field name fails everywhere in
 * this app: silently, as "" or 0, which on this path is worse than an empty
 * list — the sheet would prefill a form with zeroes and the operator would
 * write them over limits they never saw.
 *
 * The fixtures are the `planResponse` shape `planToResponse` writes, not a
 * convenient one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlanEditTest {

    /** The refusal text the sheet shows; the words are not the rule's subject. */
    private val invalidText: String =
        RuntimeEnvironment.getApplication().getString(R.string.plan_edit_invalid)

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /** The sheet's form, inflated the way the sheet inflates it. */
    private fun dialogPlanEdit(): View =
        android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.dialog_plan_edit, null)

    /**
     * The key-count line starts empty and gone; only the read fills it.
     *
     * The sheet sets the count in code when `/api/plans/{id}/keys` answers,
     * and leaves the line out entirely when it does not. The layout carried
     * `plan_edit_keys` as `android:text`, and that string is the format
     * placeholder `%1$d keys inherit this plan`: the sheet rendered the raw
     * placeholder over a gateway whose companion read did not answer. So the
     * inflated view must start with no text and GONE, which is also the state
     * the unanswered path leaves it in.
     */
    @Test
    fun `the plan key count line starts empty and hidden`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.dialog_plan_edit, null)
        val keys = view.findViewById<TextView>(R.id.plan_edit_keys)

        assertTrue(keys.text.isNullOrEmpty())
        assertEquals(View.GONE, keys.visibility)
    }

    /**
     * `GET /api/plans/{id}` answers `planToResponse` flat — no envelope — with
     * `limitTokens`/`rpmLimit` spelled the gateway's way, which is not the
     * list row's spelling of anything else.
     */
    @Test
    fun `plan detail reads every column the gateway stored`() {
        val payload = JSONObject(
            """
            {
              "id": "plan-1", "name": "Pro", "description": "the paid tier",
              "limitMicros": 0, "limitTokens": 1000000, "rpmLimit": 600,
              "tpmLimit": 100000, "rphLimit": 5000, "rpdLimit": 50000,
              "concurrencyLimit": 8, "period": "monthly", "alertPct": 80,
              "hardCutoff": true, "allowedModels": ["gpt-5.5", "claude-*"],
              "createdAt": "2026-12-01T10:00:00Z", "updatedAt": "2026-12-04T10:00:00Z"
            }
            """.trimIndent(),
        )

        val detail = PlanDetail.from(payload)

        assertEquals("plan-1", detail.id)
        assertEquals("Pro", detail.name)
        assertEquals("the paid tier", detail.description)
        assertEquals(1_000_000L, detail.limitTokens)
        assertEquals(600, detail.rpmLimit)
        assertEquals(100_000, detail.tpmLimit)
        assertEquals(5_000, detail.rphLimit)
        assertEquals(50_000, detail.rpdLimit)
        assertEquals(8, detail.concurrencyLimit)
        assertEquals("monthly", detail.period)
        assertEquals(80, detail.alertPct)
        assertTrue(detail.hardCutoff == true)
        assertEquals(listOf("gpt-5.5", "claude-*"), detail.allowedModels)
    }

    /**
     * A column the gateway omitted is absent, and absent is not zero.
     *
     * Zero is a value the gateway stores: an unlimited plan carries 0 for its
     * caps, and a form prefilled with a zero the gateway never sent writes that
     * zero back over a stored limit. So the parser keeps the two apart, and the
     * zero the gateway did send survives as a zero.
     */
    @Test
    fun `an omitted column is absent rather than a zero the gateway never sent`() {
        val detail = PlanDetail.from(
            JSONObject(
                """
                {"id": "plan-1", "name": "Default", "limitTokens": 0, "rpmLimit": 0}
                """.trimIndent(),
            ),
        )

        // Zero the gateway sent: the unlimited plan the list row shows as 0.
        assertEquals(0L, detail.limitTokens)
        assertEquals(0, detail.rpmLimit)
        // Not sent at all: nothing to prefill, so nothing to write back.
        assertNull(detail.tpmLimit)
        assertNull(detail.rphLimit)
        assertNull(detail.rpdLimit)
        assertNull(detail.concurrencyLimit)
        assertNull(detail.limitMicros)
        assertNull(detail.period)
        assertNull(detail.alertPct)
        assertNull(detail.hardCutoff)
        assertTrue(detail.allowedModels.isEmpty())
    }

    /** `GET /api/plans/{id}/keys` answers `{"id":…, "keys":N}`, not a bare count. */
    @Test
    fun `the plan key count reads the count the gateway answered`() {
        val keys = PlanKeys.from(
            JSONObject("""{"id": "plan-1", "keys": 3}"""),
        )

        assertEquals("plan-1", keys.planId)
        assertEquals(3, keys.keys)
    }

    /**
     * Both routes are pinned against the gateway's own registrations, so a
     * caller that drifts one letter fails here rather than against a 404 the
     * sheet reports as "could not be read".
     */
    @Test
    fun `the plan routes are the two the gateway registers`() {
        assertEquals("/api/plans/plan-1", DashboardApi.planUrl("plan-1"))
        assertEquals("/api/plans/plan-1/keys", DashboardApi.planKeysUrl("plan-1"))
    }

    /**
     * The write carries the name and only the limits that hold a value.
     *
     * The gateway's PUT is partial — an omitted field keeps its stored value —
     * so a blank form field must be absent from the body rather than sent as
     * zero, while a zero the operator typed is the unlimited limit and stays.
     */
    @Test
    fun `the write names only the fields that carry a value`() {
        val edited = PlanEditSheet.updateBody("Pro", 500_000L, 120)

        assertEquals("Pro", edited.optString("name"))
        assertEquals(500_000L, edited.optLong("limitTokens"))
        assertEquals(120, edited.optInt("rpmLimit"))
    }

    @Test
    fun `a blank limit is left out of the write and a typed zero is kept`() {
        val onlyName = PlanEditSheet.updateBody("Pro", null, null)

        assertTrue(onlyName.has("name"))
        // A blank field is absent from the body: the gateway's partial PUT
        // reads an omitted field as "keep the stored value".
        check(!onlyName.has("limitTokens")) { "a blank field was sent as a value" }
        check(!onlyName.has("rpmLimit")) { "a blank field was sent as a value" }

        val unlimited = PlanEditSheet.updateBody("Pro", 0L, 0)

        assertEquals(0L, unlimited.optLong("limitTokens"))
        assertEquals(0, unlimited.optInt("rpmLimit"))
    }

    /**
     * A field the operator corrected stops blocking the save.
     *
     * The save click reads `error != null` as "still invalid", and longLimit
     * is the only writer of that error. A bad entry was marked and refused;
     * the operator fixed it and tapped Save again — and the click returned
     * with no request and no message, because the mark from the refused click
     * was still on the field. The sheet was unsavable until it was reopened.
     * The field's error must follow its text, so the corrected value reaches
     * the write instead of the stale mark.
     */
    @Test
    fun `a corrected limit field drops the error that blocked the save`() {
        val tokens = dialogPlanEdit().findViewById<TextInputEditText>(R.id.plan_edit_tokens_input)
        tokens.setText("abc")

        assertNull(PlanEditSheet().longLimit(tokens, invalidText))
        assertNotNull("a non-numeric entry is marked on the field", tokens.error)

        // The correction: same field, same sheet, no reopen.
        tokens.setText("500000")
        assertEquals(500_000L, PlanEditSheet().longLimit(tokens, invalidText))
        assertNull(
            "a corrected field must reach the save, not the stale error",
            tokens.error,
        )
    }

    /**
     * The plan sheet resizes when the IME opens.
     *
     * AppTheme.Modal declared no windowSoftInputMode, so the sheet's three
     * text fields (with Save below them) sat under the keyboard with no way
     * to reach the save. adjustResize is the same mode AppHostActivity
     * declares for itself.
     */
    @Test
    fun `the plan sheet resizes for the keyboard`() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_Modal)
        val attrs = context.obtainStyledAttributes(intArrayOf(android.R.attr.windowSoftInputMode))
        try {
            assertEquals(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                attrs.getInt(0, -1),
            )
        } finally {
            attrs.recycle()
        }
    }

    /**
     * rpmLimit inherits the clear, and re-marks only its own overflow.
     *
     * The overflow refusal is rpmLimit's, written over the clear longLimit
     * just performed — and it has to be as correctable as longLimit's own,
     * for the same reason: the field is the same field the operator is
     * typing into.
     */
    @Test
    fun `a corrected rpm field drops the error the overflow wrote`() {
        val rpm = dialogPlanEdit().findViewById<TextInputEditText>(R.id.plan_edit_rpm_input)
        rpm.setText("99999999999") // past Int.MAX_VALUE

        assertNull(PlanEditSheet().rpmLimit(rpm, invalidText))
        assertNotNull("a value the field cannot hold is marked", rpm.error)

        rpm.setText("600")
        assertEquals(600, PlanEditSheet().rpmLimit(rpm, invalidText))
        assertNull("the corrected value must reach the save", rpm.error)
    }
}