package go.ninerouter.app

import android.content.Context
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The dashboard bar against a real fragment, which is where the origin check
 * stops being a decision and becomes what the operator sees.
 *
 * [navigableTarget] decides; this asserts the two effects whose absence would
 * make the decision worthless on a device: the WebView never loads the
 * foreign host (the shadow records exactly what was asked of it), and nothing
 * is persisted - a rejected URL in `last_url` would load on the next open,
 * which is the same phishing surface one screen later.
 *
 * The dashboard fragment is opened through the real host activity rather than
 * inflated on its own, because the bar, the error view and the prefs it writes
 * are only wired once the fragment has a view - a layout check would pass
 * with a listener that wires none of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardNavigationTest {

    private lateinit var controller: ActivityController<AppHostActivity>
    private lateinit var activity: AppHostActivity

    private fun context(): Context = ApplicationProvider.getApplicationContext<Context>()

    private val dashboardUrl: String
        get() = GatewayConfig(activity).dashboardUrl()

    private val prefs = context().getSharedPreferences("dashboard", Context.MODE_PRIVATE)

    @Before
    fun openDashboard() {
        // `lastUrl` is a companion object, so it survives the previous test's
        // application; the prefs row must not outlive it either.
        DashboardFragment.clearLastUrl(context())
        controller = Robolectric.buildActivity(AppHostActivity::class.java).setup()
        activity = controller.get()
        activity.showDashboard()
        activity.supportFragmentManager.executePendingTransactions()
    }

    @After
    fun closeActivity() {
        // Detaches the fragment's view, so the load-when-ready thread's post
        // (it waits up to 20s for a listener that is not here) has nothing to
        // write to after the test is done.
        controller.close()
    }

    private fun type(address: String) {
        val bar = activity.findViewById<EditText>(R.id.dash_url_input)
        bar.setText(address)
        bar.onEditorAction(EditorInfo.IME_ACTION_GO)
    }

    @Test
    fun `a non-Go action is not consumed`() {
        val bar = activity.findViewById<EditText>(R.id.dash_url_input)
        bar.setText("http://localhost:1111/")

        // TextView.onEditorAction is void, so the action goes through the
        // listener the fragment wired: the shape the framework itself uses.
        val listener = shadowOf(bar).onEditorActionListener
        val consumed = listener.onEditorAction(bar, EditorInfo.IME_ACTION_NONE, null)

        // An action that is not GO belongs to whoever sent it - the IME's own
        // handler or the accessibility service. Consumed, it reaches neither
        // and the operator gets no feedback either.
        assertFalse("a non-Go IME action was consumed", consumed)
    }

    @Test
    fun `a foreign host typed into the bar never reaches the WebView`() {
        type("http://www.example.com/login")

        val webView = activity.findViewById<WebView>(R.id.webview)
        // Nothing was loaded at all: the dashboard waits for its listener and
        // the typed address never got past the check, so the WebView stands
        // on the dashboard's own address rather than on the foreign host.
        val loaded = shadowOf(webView).lastLoadedUrl
        assertTrue(
            "the WebView was asked to load $loaded",
            loaded == null || loaded == dashboardUrl,
        )
    }

    @Test
    fun `a rejected address is not remembered and the error view says why`() {
        type("https://www.example.com/login")

        val errorView = activity.findViewById<View>(R.id.error_view)
        assertEquals(
            View.VISIBLE,
            errorView.visibility,
        )
        assertNull(
            "a rejected address was written to last_url",
            prefs.getString("last_url", null),
        )
    }

    @Test
    fun `the bar restores the good address, not the rejected one`() {
        type("http://evil.example")

        val bar = activity.findViewById<EditText>(R.id.dash_url_input)
        assertEquals(
            dashboardUrl,
            bar.text.toString(),
        )
    }

    @Test
    fun `the dashboard's own address still loads when typed`() {
        val target = dashboardUrl + "agents"
        type(target)

        val webView = activity.findViewById<WebView>(R.id.webview)
        assertEquals(
            target,
            shadowOf(webView).lastLoadedUrl,
        )
        assertEquals(
            View.GONE,
            activity.findViewById<View>(R.id.error_view).visibility,
        )
    }

    @Test
    fun `a loopback port of the operator's own choosing loads when typed`() {
        type("http://localhost:9999/")

        val webView = activity.findViewById<WebView>(R.id.webview)
        assertEquals(
            "http://localhost:9999/",
            shadowOf(webView).lastLoadedUrl,
        )
    }
}