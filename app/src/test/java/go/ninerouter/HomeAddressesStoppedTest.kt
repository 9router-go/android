package go.ninerouter.app

import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The address card drops the connector addresses of a stopped gateway.
 *
 * Both rebuild calls used to sit inside the alive branch of
 * [HomeFragment.applyStatus], so the running→stopped edge never cleared the
 * card: the rows listed Cloudflare and Tailscale hosts of a gateway that was
 * no longer listening, and a tap copied a dead address.
 *
 * The publisher reads are served by a one-connection loopback listener the
 * way [go.ninerouter.app.ApiClientObjectTest] does it: the module has no
 * mock-web-server dependency, and closing the socket is exactly what a
 * stopped gateway does to those reads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeAddressesStoppedTest {

    private lateinit var app: android.content.Context
    private lateinit var worker: ExecutorService
    private var server: ServerSocket? = null
    private var serving = false

    @Before
    fun startServer() {
        app = RuntimeEnvironment.getApplication()
        worker = Executors.newSingleThreadExecutor()
    }

    @After
    fun stopServer() {
        serving = false
        server?.close()
        worker.shutdownNow()
        // Leave the production defaults behind: these preferences are shared
        // with every other test class in this JVM.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    /**
     * Answers both publisher reads with one body: `tunnel` for the Cloudflare
     * status, the top-level `tunnelUrl` for the Tailscale check.
     */
    private fun serveConnectors() {
        server?.close()
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server = listener
        serving = true
        worker.execute {
            while (serving) {
                val conn = try {
                    listener.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    sock.getInputStream().bufferedReader().let { reader ->
                        while (true) if (reader.readLine().isNullOrEmpty()) break
                    }
                    val bytes = TUNNEL_UP.toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 200 X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + bytes,
                    )
                }
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = listener.localPort.toString()
        }
    }

    /** Stops answering: what every read gets from a stopped gateway. */
    private fun stopServingConnectors() {
        serving = false
        server?.close()
    }

    private fun <T> withHome(body: (View, HomeFragment) -> T): T {
        val controller: ActivityController<androidx.fragment.app.FragmentActivity> =
            Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java).setup()
        val fragment = HomeFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "home")
            .commitNowAllowingStateLoss()
        // The poller the fragment starts on resume posts its own applyStatus
        // once a second from a background thread, and would race the scenario
        // below — consuming the running→stopped edge with a status of its
        // own. Pausing the host interrupts that thread; idling drains the
        // one-shot resume read that is still in flight.
        controller.pause().stop()
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        val root = fragment.requireView()
        val result = body(root, fragment)
        controller.pause().stop().destroy()
        return result
    }

    /** The rows' texts, polled until [settled] holds of them or time runs out. */
    private fun rowTexts(list: LinearLayout, settled: (List<String>) -> Boolean): List<String> {
        val deadline = System.currentTimeMillis() + 5_000
        fun texts(): List<String> = (0 until list.childCount).map { i ->
            val row = list.getChildAt(i) as LinearLayout
            (0 until row.childCount).flatMap { j ->
                when (val child = row.getChildAt(j)) {
                    is TextView -> listOf(child.text.toString())
                    is LinearLayout ->
                        (0 until child.childCount)
                            .mapNotNull { (child.getChildAt(it) as? TextView)?.text?.toString() }
                    else -> emptyList()
                }
            }.joinToString("\n")
        }
        var rows = texts()
        while (!settled(rows) && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!settled(texts().also { rows = it })) Thread.sleep(5)
        }
        return rows
    }

    @Test
    fun `a stopped gateway's card keeps only the two local rows`() {
        withHome { root, fragment ->
            val list = root.findViewById<LinearLayout>(R.id.address_list)
            serveConnectors()
            // A gateway up, with both connectors published onto it: the
            // stopped→running edge forces the card's read.
            fragment.applyStatusForTest(true)

            val alive = rowTexts(list) { it.any { r -> r.contains("trycloudflare") } }
            check(alive.any { it.contains("tun-abc.trycloudflare.com") }) {
                "the Cloudflare row was never painted: $alive"
            }
            check(alive.any { it.contains("lwx.ts.net") }) {
                "the Tailscale row was never painted: $alive"
            }

            // The gateway stops: the reads now fail, and the card must not keep
            // listing hosts nothing answers on.
            stopServingConnectors()
            fragment.applyStatusForTest(false)

            val stopped = rowTexts(list) { it.none { r -> r.contains("trycloudflare") } }
            check(stopped.none { it.contains("trycloudflare") }) {
                "the Cloudflare row survived the gateway: $stopped"
            }
            check(stopped.none { it.contains("ts.net") }) {
                "the Tailscale row survived the gateway: $stopped"
            }
            assertEquals(1, list.childCount)
            // The local row stays: a loopback bind has no LAN address to
            // show, so "this device" is the one local row the card keeps -
            // the address the operator reads the stopped gateway back up on.
            check(stopped.any { it.contains("127.0.0.1") }) {
                "the local row went with the connectors: $stopped"
            }
        }
    }

    private companion object {
        const val TUNNEL_UP =
            """{"tunnel":{"enabled":true,"running":true,"publicUrl":"https://tun-abc.trycloudflare.com"},
               "tunnelUrl":"https://lwx.ts.net"}"""
    }
}