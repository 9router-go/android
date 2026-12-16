package go.ninerouter.app

import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.After
import org.junit.Assert.assertEquals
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
 * A gateway that answers `health` with an error status is reported as the
 * answer it gave, not as a gateway that did not answer.
 *
 * The readiness probe answered `responseCode == 200`, so a gateway answering
 * 500 — a booted process with a failed dependency — and a closed port were
 * the same verdict. The dashboard's wait then burned its whole 20 s budget
 * and told the operator "the gateway did not answer on <url>" about a
 * gateway that had answered every poll.
 *
 * The proof is the paint: a loopback answers `health` with 500, the
 * dashboard is launched against it, and the error line names the code. The
 * wait resolves on the first answer now; on the defective code it resolved
 * only after the budget, which is the patience this test allows for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardAnsweredErrorTest {

    private lateinit var server: ServerSocket
    private lateinit var serving: Thread

    @Before
    fun startErroringHealthServer() {
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        serving = serveHealth("500 Internal Server Error")
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        GatewayConfig(app).host = "127.0.0.1"
        GatewayConfig(app).port = server.localPort.toString()
        DashboardFragment.clearLastUrl(app)
    }

    @After
    fun stopErroringHealthServer() {
        server.close()
        serving.interrupt()
    }

    @Test
    fun `the error line names the code the gateway answered with`() {
        val controller: ActivityController<FragmentActivity> =
            Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = DashboardFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "dashboard")
            .commitNowAllowingStateLoss()

        val view = fragment.requireView()
        val errorView: View = view.findViewById(R.id.error_view)
        val errorText: TextView = view.findViewById(R.id.error_text)

        // The waiter polls on a daemon thread and posts the result back, so
        // the main looper is idled until the answer lands. The bound covers
        // the waiter's full budget: a wait that never resolves must fail
        // here, not pass by outliving the assertion.
        val deadline = System.currentTimeMillis() + 30_000
        while (
            errorView.visibility != View.VISIBLE &&
            System.currentTimeMillis() < deadline
        ) {
            shadowOf(Looper.getMainLooper()).idle()
            if (errorView.visibility != View.VISIBLE) Thread.sleep(10)
        }

        assertEquals("the error view never appeared", View.VISIBLE, errorView.visibility)
        assertTrue(
            "the error line must name the code the gateway answered with: ${errorText.text}",
            errorText.text.contains("500"),
        )

        controller.pause().stop().destroy()
    }

    /** Answers every accepted connection's health request with [statusLine]. */
    private fun serveHealth(statusLine: String) = Thread {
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
                            "HTTP/1.1 $statusLine\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(),
                        )
                        flush()
                    }
                }
            }
        } catch (_: Exception) {
            // The socket closed under us: the server is being torn down.
        }
    }.apply { isDaemon = true; start() }
}