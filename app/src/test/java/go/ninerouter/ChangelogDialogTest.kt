package go.ninerouter.app

import android.os.Looper
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The find box's state across a retry.
 *
 * `render` re-renders the changelog but nothing cleared the search text, the
 * match counter or the marks array, so after a retry the counter read
 * "n of m" over a document with no highlight and the search key answered 0
 * from empty marks — two answers for one query. The retry now clears the
 * box, whose own listener retires the counter.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChangelogDialogTest {

    @After
    fun restoreGatewayConfig() {
        GatewayConfig(RuntimeEnvironment.getApplication()).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    @Test
    fun `retry clears the find box and its counter`() {
        // A dead port: the retry's fetch fails fast rather than reaching for
        // a gateway that may be listening on the workstation.
        GatewayConfig(RuntimeEnvironment.getApplication()).apply {
            host = "127.0.0.1"
            port = "1"
        }

        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val dialog = ChangelogDialog()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, dialog, "changelog")
            .commitNowAllowingStateLoss()

        val view = dialog.requireView()
        val search = view.findViewById<EditText>(R.id.changelog_search)
        val count = view.findViewById<TextView>(R.id.changelog_search_count)

        // A query in the box when the retry is tapped: the box's listener
        // runs the real screen's path, and the counter it names is the state
        // the retry must retire with it. (Robolectric runs no page script,
        // so the highlight callback never comes back; the box and the
        // counter are what this test can observe.)
        search.setText("vault")
        check(search.text.toString() == "vault") { "the fixture query must sit in the box" }

        view.findViewById<Button>(R.id.changelog_retry).performClick()

        check(search.text.toString().isEmpty()) {
            "retry must clear the find box: ${search.text}"
        }
        check(count.visibility == android.view.View.GONE) {
            "retry must retire the counter with the box"
        }
    }

    @Test
    fun `the changelog error line is the resource`() {
        GatewayConfig(RuntimeEnvironment.getApplication()).apply {
            host = "127.0.0.1"
            port = "1"
        }

        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val dialog = ChangelogDialog()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, dialog, "changelog")
            .commitNowAllowingStateLoss()

        val view = dialog.requireView()
        val errorText = view.findViewById<TextView>(R.id.changelog_error_text)
        val web = view.findViewById<WebView>(R.id.changelog_webview)

        // The null-markdown path, driven the way the page completes it: the
        // page finishes with nothing fetched yet, so the fetch runs against
        // the dead port and the gateway answers nothing.
        web.webViewClient.onPageFinished(web, "data:text/html")
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }

        assertEquals(
            "the offline line must come from resources, not a Kotlin literal",
            RuntimeEnvironment.getApplication().getString(R.string.changelog_error_offline),
            errorText.text.toString(),
        )
    }
}