package go.ninerouter.app

import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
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
 * The headroom row, painted from the payload the gateway actually writes.
 *
 * The fixture is the map `headroom.GetHeadroomStatus` builds in
 * `internal/headroom/detect.go` (`installed`, `path`, `running`, `python`,
 * `localUrl`, `canStart`, `version`, `extras`) with the three keys
 * `HandleHeadroomStatus` adds around it (`url`, `managedPid`, `engine`), not a
 * convenient invented shape. The screen reads those keys by name, so a fixture
 * that guessed a name would let the row render empty against a gateway that
 * answered.
 *
 * Rendered through the fragment rather than by asserting the layout's ids,
 * because the claim is about what an operator reads once the gateway has
 * answered: which rows exist, what they state, and which verbs are offered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HeadroomRowTest {

    /**
     * Attaches [HomeFragment] to a host activity the way the app does, so its
     * view exists and the row is painted by the same path production uses.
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

    /**
     * A running, loopback, locally installed proxy: the body the gateway writes
     * for the state most of this app's operators are in.
     */
    private fun aRunningProxy(): JSONObject = JSONObject(
        """
        {
          "installed": true,
          "path": "/data/user/0/go.ninerouter.app/files/headroom/headroom-proxy.py",
          "running": true,
          "python": "/system/bin/python3",
          "localUrl": true,
          "canStart": true,
          "version": "0.4.2",
          "extras": [],
          "url": "http://127.0.0.1:8765",
          "managedPid": 4231,
          "engine": "builtin"
        }
        """.trimIndent(),
    )

    /** The label/value pairs the card painted, in the order they were painted. */
    private fun rows(list: LinearLayout): List<Pair<String, String>> =
        (0 until list.childCount).mapNotNull { list.getChildAt(it) as? TextView }
            .map { row ->
                val text = row.text.toString()
                val label = text.substringBefore(": ")
                val value = text.removePrefix("$label: ")
                label to value
            }

    @Test
    fun `the row states the running proxy the gateway reported`() {
        val painted = withHome { root, fragment ->
            fragment.renderHeadroom(HeadroomStatus.from(aRunningProxy()))
            rows(root.findViewById(R.id.headroom_list))
        }
        assertEquals("State" to "Running", painted.first())
        // The pid is only stated when the gateway has one: a proxy it started
        // and then lost would otherwise read as a measured pid of 0.
        assertEquals("Version" to "0.4.2", painted[1])
        assertEquals("PID" to "4231", painted[2])
        assertEquals("URL" to "http://127.0.0.1:8765", painted[3])
    }

    /**
     * A stopped proxy has no pid row, and a not-installed proxy says so rather
     * than saying "Stopped" about something that was never there.
     */
    @Test
    fun `a stopped proxy states its state without a pid it does not have`() {
        val painted = withHome { root, fragment ->
            val stopped = aRunningProxy()
                .put("running", false)
                .put("managedPid", JSONObject.NULL)
            fragment.renderHeadroom(HeadroomStatus.from(stopped))
            rows(root.findViewById(R.id.headroom_list))
        }
        assertEquals("State" to "Stopped", painted.first())
        check(painted.none { it.first == "PID" }) {
            "a stopped proxy was given a pid row: $painted"
        }
    }

    @Test
    fun `an uninstalled proxy reads as not installed rather than stopped`() {
        val state = withHome { root, fragment ->
            val never = JSONObject(
                """
                {
                  "installed": false,
                  "running": false,
                  "python": null,
                  "localUrl": true,
                  "canStart": false,
                  "version": null,
                  "url": "http://127.0.0.1:8765",
                  "managedPid": null,
                  "engine": "builtin"
                }
                """.trimIndent(),
            )
            fragment.renderHeadroom(HeadroomStatus.from(never))
            rows(root.findViewById(R.id.headroom_list))
        }
        assertEquals("State" to "Not installed", state.first())
        check(state.none { it.first == "Version" }) {
            "a proxy with no version was given a version row: $state"
        }
    }

    /**
     * Start is offered only where the gateway will accept it.
     *
     * `canStart` is the gateway's own `installed && localUrl`, and a start on
     * an external proxy answers `EXTERNAL_PROXY`. Leaving the verb enabled on
     * that state is a button that always fails, so it is disabled here; Stop and
     * Restart stay offered because the gateway answers both regardless.
     */
    @Test
    fun `start is disabled for a proxy the gateway will not start itself`() {
        val external = withHome { root, fragment ->
            val body = aRunningProxy()
                .put("localUrl", false)
                .put("canStart", false)
            fragment.renderHeadroom(HeadroomStatus.from(body))
            root.findViewById<Button>(R.id.button_headroom_start)
        }
        check(!external.isEnabled) {
            "start is offered for an external proxy the gateway refuses to start"
        }
    }

    /**
     * The gateway that did not answer leaves the card honest and the verbs off.
     *
     * This is the state an operator is most likely to see this card in - the
     * gateway is down - and three enabled buttons over it would each answer
     * with a connection refusal one tap at a time.
     */
    @Test
    fun `an unanswered gateway disables every verb`() {
        val verbs = withHome { root, fragment ->
            fragment.renderHeadroom(null)
            listOf(
                root.findViewById<Button>(R.id.button_headroom_start),
                root.findViewById<Button>(R.id.button_headroom_stop),
                root.findViewById<Button>(R.id.button_headroom_restart),
            )
        }
        check(verbs.none { it.isEnabled }) {
            "a verb is still offered while the gateway is unanswered"
        }
    }
}