package go.ninerouter.app

import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import go.ninerouter.app.R
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The System card's row replacement.
 *
 * Two callers read this card's numbers: the cold start's own
 * [HomeFragment.loadSystemStats], and the status poller's stopped-to-running
 * edge, which re-reads it once the gateway starts answering. The answer was
 * appended to whatever the list already held, so the second read stacked its
 * rows under the first one's - a card answered twice read as two "System state
 * unreadable" lines under one version row, or as the failing answer under the
 * good rows.
 *
 * The rows are painted through [HomeFragment.renderSystemStatsForTest], the
 * seam the other card tests use: the fragment owns the row construction, and
 * the answer is a direct input here rather than something a test waits for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemStatsRowsTest {

    /** Attaches [HomeFragment] to a host activity the way the app does. */
    private fun <T> withHome(body: (LinearLayout, HomeFragment) -> T): T {
        // HomeFragment.onViewCreated fires the whole load stack through
        // ApiClient, whose base URL comes from GatewayConfig: unpinned that is
        // 127.0.0.1:20130, the developer's live gateway. Pin it, and prove the
        // pin landed, before the attach.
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
        val result = body(root.findViewById(R.id.system_list), fragment)
        controller.pause().stop().destroy()
        return result
    }

    /** How many rows carry [label] as their label half. */
    private fun rowsLabelled(list: LinearLayout, label: String): Int {
        var n = 0
        for (i in 0 until list.childCount) {
            val text = (list.getChildAt(i) as? TextView)?.text?.toString() ?: continue
            if (text.startsWith("$label: ")) n++
        }
        return n
    }

    private val unreadable: String
        get() = ApplicationProvider.getApplicationContext<android.content.Context>()
            .getString(R.string.system_unreadable)

    private val version: String
        get() = ApplicationProvider.getApplicationContext<android.content.Context>()
            .getString(R.string.system_gateway_version)

    @Test
    fun `two consecutive failing reads leave one unreadable row`() {
        withHome { list, fragment ->
            fragment.renderSystemStatsForTest(list, ApiClient.Result.Unreadable("no gateway"))
            fragment.renderSystemStatsForTest(list, ApiClient.Result.Unreadable("still no gateway"))

            assertEquals(
                "the second read must replace the first one's answer, not stack under it",
                1,
                rowsLabelled(list, unreadable),
            )
        }
    }

    @Test
    fun `the version row survives a read that fails`() {
        withHome { list, fragment ->
            fragment.renderSystemStatsForTest(list, ApiClient.Result.Unreachable("port closed"))

            assertEquals(
                "the version row is the one the card must never be without",
                1,
                rowsLabelled(list, version),
            )
        }
    }

    @Test
    fun `an answering read replaces the rows a failing one left`() {
        withHome { list, fragment ->
            fragment.renderSystemStatsForTest(list, ApiClient.Result.Unreadable("no gateway"))
            fragment.renderSystemStatsForTest(
                list,
                ApiClient.Result.Ok(
                    JSONObject(
                        """{"databaseSizeBytes":2048,"usageHistoryCount":12,"requestDetailsCount":34}""",
                    ),
                ),
            )

            assertEquals(
                "the unreadable line describes the last read, not both of them",
                0,
                rowsLabelled(list, unreadable),
            )
            assertEquals(1, rowsLabelled(list, version))
        }
    }
}