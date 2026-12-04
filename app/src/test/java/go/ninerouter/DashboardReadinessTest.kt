package go.ninerouter.app

import android.os.Looper
import android.view.View
import android.webkit.WebView
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The dashboard's readiness wait must ask the shared probe, not its own copy.
 *
 * The fragment used to carry a private `waitForListener` that re-implemented
 * [GatewayProbe.answersBlocking] line for line. Two copies of the readiness
 * rule drift: a fix to the probe's semantics lands for one caller and not the
 * other, and the copy nobody edits is the one on the screen operators watch.
 *
 * The proof is wiring, not structure: a loopback server answers `health` with
 * 200, the fragment is launched against it, and the dashboard is only loaded
 * when that answer comes back. A fragment that never consults readiness — or
 * consults its own stale rule — never reaches the load, and this fails. The
 * 20 s budget the loop owns is longer than the test waits, so a lost answer
 * surfaces here rather than on a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardReadinessTest {

    private lateinit var server: ServerSocket
    private lateinit var serving: Thread
    private lateinit var config: GatewayConfig

    /** Answers one `GET /health` per accepted connection with 200. */
    private fun serveHealth() = Thread {
        try {
            while (!Thread.currentThread().isInterrupted) {
                server.accept().use { socket ->
                    socket.getInputStream().bufferedReader().let { reader ->
                        // Drain the request head; the body is not used by the probe.
                        var line = reader.readLine()
                        while (!line.isNullOrEmpty()) line = reader.readLine()
                    }
                    socket.getOutputStream().apply {
                        write(
                            "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(),
                        )
                        flush()
                    }
                }
            }
        } catch (_: Exception) {
            // The socket closed under us: the server is being torn down.
        }
    }.apply { isDaemon = true }

    @Before
    fun startHealthServer() {
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        serving = serveHealth().also { it.start() }
        config = GatewayConfig(ApplicationProvider.getApplicationContext())
        config.host = "127.0.0.1"
        config.port = server.localPort.toString()
        DashboardFragment.clearLastUrl(ApplicationProvider.getApplicationContext())
    }

    @After
    fun stopHealthServer() {
        server.close()
        serving.interrupt()
    }

    @Test
    fun `the dashboard loads through the shared readiness probe`() {
        val controller: ActivityController<FragmentActivity> =
            Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = DashboardFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "dashboard")
            .commitNowAllowingStateLoss()

        val view = fragment.requireView()
        val errorView: View = view.findViewById(R.id.error_view)
        val webView: WebView = view.findViewById(R.id.webview)
        val target = GatewayConfig(fragment.requireContext()).dashboardUrl()

        // The fragment polls on a daemon thread and posts the result back, so
        // the main looper is idled until the answer lands. The bound is the
        // test's patience, not the fragment's 20 s budget: a wait that never
        // resolves must fail here, not pass by outliving the assertion.
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (shadowOf(webView).lastLoadedUrl != null ||
                errorView.visibility == View.VISIBLE
            ) {
                return@repeat
            }
            Thread.sleep(10)
        }

        val loaded = shadowOf(webView).lastLoadedUrl
        assertNotNull(
            "the dashboard never loaded: the readiness wait did not resolve through the probe",
            loaded,
        )
        assertEquals("the dashboard loaded a page other than the gateway's", target, loaded)
        assertEquals(
            "an error view appeared for a gateway that was answering",
            View.GONE,
            errorView.visibility,
        )

        controller.pause().stop().destroy()
    }
}