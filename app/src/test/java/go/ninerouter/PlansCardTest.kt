package go.ninerouter.app

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The plans card, proven at the render rather than at the wiring.
 *
 * [DashboardApi.plans] and [PlanEntry.listFrom] are already pinned by
 * [DashboardContractTest]; what is not proven anywhere is the row set this
 * card paints from them, and the empty state an operator sees on a gateway
 * with no plan of its own (the gateway always writes the default plan, but a
 * gateway that is down answers with an empty list, and the card must not
 * claim plans exist when it saw none). Attaching the real fragment makes both
 * claims against the real layout: an id the renderer fills but the layout
 * dropped is the null findViewById that closes the app on Home.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlansCardTest {

    /** Attaches [HomeFragment] the way the app does; see HomeVerbsTest.withHome. */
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

    @Test
    fun `every plan the gateway answered renders as one row with its two limits`() {
        withHome { root, fragment ->
            // The card is in the layout at all: a renderer wired to a deleted
            // card fails at runtime with a null findViewById.
            root.findViewById<View>(R.id.plans_card)
            val list = root.findViewById<LinearLayout>(R.id.plans_list)
            val empty = root.findViewById<TextView>(R.id.plans_empty)
            check(list.childCount == 0) { "the card starts empty before the read answers" }

            fragment.renderPlansForTest(
                listOf(
                    PlanEntry(id = "default", name = "Default", limitTokens = 200_000, rpmLimit = 60),
                    PlanEntry(id = "pro", name = "", limitTokens = 1_000_000, rpmLimit = 600),
                ),
            )

            check(list.childCount == 2) { "two plans drew ${list.childCount} rows" }
            // A plan with no name falls back to its id, which the gateway
            // always writes; the limits are stated, including 0 for unlimited.
            val firstRow = list.getChildAt(0) as LinearLayout
            check((firstRow.getChildAt(0) as TextView).text == "Default") { "${(firstRow.getChildAt(0) as TextView).text}" }
            check((firstRow.getChildAt(1) as TextView).text == "200000 tokens · 60 rpm") {
                "${(firstRow.getChildAt(1) as TextView).text}"
            }
            val secondRow = list.getChildAt(1) as LinearLayout
            check((secondRow.getChildAt(0) as TextView).text == "pro") {
                "${(secondRow.getChildAt(0) as TextView).text}"
            }
            check((secondRow.getChildAt(1) as TextView).text == "1000000 tokens · 600 rpm") {
                "${(secondRow.getChildAt(1) as TextView).text}"
            }
            check(empty.visibility == View.GONE) { "the empty text is visible on a card with plans" }
        }
    }

    /**
     * A row opens the plan's edit sheet, and the row it reports is the one
     * the operator tapped.
     *
     * [DashboardApi.plans] is a list read the card already painted; what was
     * missing was the write path behind it, so this is the binding between a
     * rendered row and the sheet that reads the plan back before it writes.
     * Attaching the real fragment makes the claim against the real rows — a
     * click listener the renderer dropped is a row that silently does nothing.
     */
    @Test
    fun `a plan row opens the edit sheet for the plan it holds`() {
        withHome { root, fragment ->
            val list = root.findViewById<LinearLayout>(R.id.plans_list)
            val opened = mutableListOf<String>()
            fragment.renderPlansForTest(
                listOf(
                    PlanEntry(id = "default", name = "Default", limitTokens = 200_000, rpmLimit = 60),
                    PlanEntry(id = "pro", name = "Pro", limitTokens = 1_000_000, rpmLimit = 600),
                ),
            ) { opened.add(it.id) }

            check(list.childCount == 2) { "two plans drew ${list.childCount} rows" }
            // The row names itself for TalkBack: a clickable row with no
            // description is a silent tap target.
            val firstRow = list.getChildAt(0) as LinearLayout
            check(firstRow.contentDescription == "Edit Default") { "${firstRow.contentDescription}" }

            firstRow.performClick()
            check(opened == listOf("default")) { "a tap on the first row opened $opened" }
            (list.getChildAt(1) as LinearLayout).performClick()
            check(opened == listOf("default", "pro")) { "a tap on the second row opened $opened" }
        }
    }

    @Test
    fun `a gateway that answered nothing shows the empty text and no rows`() {
        withHome { root, fragment ->
            val list = root.findViewById<LinearLayout>(R.id.plans_list)
            val empty = root.findViewById<TextView>(R.id.plans_empty)
            val count = root.findViewById<TextView>(R.id.plans_count)

            // A gateway that is down reads as an empty list (DashboardApi.plans
            // answers emptyList off any non-Ok), so this is the state the card
            // is in on a cold start before the service has brought the
            // gateway up - it must not render a row from it.
            fragment.renderPlansForTest(emptyList())

            check(list.childCount == 0) { "an empty answer drew rows" }
            check(empty.visibility == View.VISIBLE) { "the empty text is hidden with no plans" }
            check(count.text == "0 plans") { "${count.text}" }
        }
    }
}