package go.ninerouter.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.json.JSONObject

/**
 * The runtime log-level switch's two pins.
 *
 * The gateway parses exactly `debug`, `info`, `warn` and `error`
 * (`internal/handlers/consolelog.go`, `log.ParseLevel`) and answers 400 for
 * anything else, so a level the app invented would be refused and the switch
 * would lie. Both halves of the contract are pinned here: the map from the
 * switch, and the request [DashboardApi.setConsoleLogLevel] actually sends.
 *
 * A raw loopback [ServerSocket] rather than a test HTTP library, the same way
 * DashboardAuthClientRotateTest does it: the module has no mock-web-server
 * dependency, and the claims here are the route and the body key, which only
 * the request on the wire carries. Building the body in the test instead proved
 * nothing - renaming the route or the key left the suite green while the
 * Settings switch answered 400.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConsoleLogLevelTest {

    private lateinit var server: ServerSocket
    private lateinit var executor: java.util.concurrent.ExecutorService
    private var acceptLoop = true

    /**
     * Every request the pinned gateway received, headers and body.
     *
     * Thread-safe because the accept loop writes it and the test thread reads
     * it, and because an uncaught exception from this class's own threads is
     * reported against whichever neighbouring `runTest` is open when it leaves
     * the sandbox.
     */
    private val requests = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Before
    fun startServer() {
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
        executor.execute {
            // The whole body is guarded, not just accept(): shutdownNow
            // interrupts a thread that may sit inside read or write, and an
            // IOException escaping here lands in some other class's runTest.
            while (acceptLoop) {
                try {
                    server.accept().use { sock ->
                        requests += readRequest(sock)
                        val reply = "{}"
                        val bytes = reply.toByteArray()
                        sock.getOutputStream().write(
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray() + bytes,
                        )
                    }
                } catch (_: Exception) {
                    return@execute
                }
            }
        }
    }

    @After
    fun stopServer() {
        acceptLoop = false
        server.close()
        executor.shutdownNow()
    }

    /**
     * Reads one request: the head up to the blank line, then the declared
     * body. A single small request fits the first packet, but the body has to
     * be consumed for the client's write to complete.
     */
    private fun readRequest(sock: Socket): String {
        val inb = sock.getInputStream()
        val head = StringBuilder()
        while (!head.contains("\r\n\r\n")) {
            val c = inb.read()
            if (c < 0) break
            head.append(c.toChar())
        }
        val body = StringBuilder()
        val length = CONTENT_LENGTH.find(head)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        repeat(length) {
            val c = inb.read()
            if (c < 0) return@repeat
            body.append(c.toChar())
        }
        return head.toString() + body.toString()
    }

    @Test
    fun `the switch maps onto the two levels the gateway parses`() {
        assertEquals("debug", logLevelFor(debug = true))
        assertEquals("info", logLevelFor(debug = false))
    }

    /**
     * The route and the body key, taken off the wire rather than rebuilt in
     * the test: `{"level":…}` is the exact shape, and a different route or
     * key answers "missing log level" as a 400.
     */
    @Test
    fun `the put the switch sends carries the level the handler reads`() = runTest {
        pinGatewayToLoopback()

        val accepted = withContext(Dispatchers.IO) {
            DashboardApi(RuntimeEnvironment.getApplication())
                .setConsoleLogLevel(logLevelFor(debug = true))
        }

        val request = requests.singleOrNull()
        assertTrue(
            "the gateway received ${requests.size} requests; expected the one PUT",
            request != null,
        )
        assertEquals(
            "the switch's write went somewhere other than the console-logs route",
            "PUT /api/translator/console-logs/level HTTP/1.1",
            request!!.lineSequence().first(),
        )
        val body = request.substring(request.indexOf("\r\n\r\n") + 4)
        assertEquals(
            "the body key the handler reads is `level`; the gateway would " +
                "answer 400 for anything else",
            "debug",
            JSONObject(body).optString("level"),
        )
        assertEquals("a 200 is what the route answers for a level it parses", true, accepted)
    }

    /**
     * Points the client at this test's listener, and nowhere near a gateway
     * a developer happens to be running on 20130.
     */
    private fun pinGatewayToLoopback() {
        GatewayConfig(RuntimeEnvironment.getApplication()).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
    }

    private companion object {
        val CONTENT_LENGTH = Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE)
    }
}