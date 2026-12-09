package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * What a 2xx that is not a JSON array reports.
 *
 * Every list screen — keys, combos, guardrail policies and guardrail logs —
 * reads through [ApiClient.getArray], and all four readers collapse a non-Ok
 * answer to an empty list. So a 200 whose body is not an array (a stream a
 * proxy truncated, an object on a route that used to be a list, an error page
 * a middlebox substituted) used to be parsed with
 * `runCatching { JSONArray(text) }.getOrDefault(JSONArray())` and answered
 * [ArrayResult.Ok] with zero items: the screens drew “no keys” over a gateway
 * whose answer was broken, and nothing told that apart from a real empty read.
 *
 * No request leaves the device: [ApiClient.baseUrl] resolves through
 * [GatewayConfig]’s preferences, which are pointed at a one-connection
 * loopback listener for the duration of each test — the pattern
 * [TelegramClientTest] uses, because the module has no mock-web-server
 * dependency and none is available offline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiClientArrayTest {

    private lateinit var app: Context
    private lateinit var server: ServerSocket
    private lateinit var executor: ExecutorService
    private var acceptLoop = true

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        acceptLoop = false
        if (::server.isInitialized) server.close()
        if (::executor.isInitialized) executor.shutdownNow()
        // Leave the production defaults behind: these preferences are shared
        // with every other test class in this JVM.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    /** Answers every request with [code] and [reply]; points the client at it. */
    private fun serve(code: Int, reply: String) {
        if (::executor.isInitialized) executor.shutdownNow()
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    // A GET carries no body; reading to the blank line is what
                    // lets the write below reach the socket.
                    sock.getInputStream().bufferedReader().let { reader ->
                        while (true) if (reader.readLine().isNullOrEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    val bytes = reply.toByteArray()
                    out.write(
                        ("HTTP/1.1 $code ${if (code == 200) "OK" else "Bad Request"}\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(),
                    )
                    out.write(bytes)
                    out.flush()
                }
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
    }

    private fun getArray(path: String): ArrayResult =
        runBlocking { ApiClient(app).getArray(path) }

    /**
     * The defect: a 200 that stops mid-array — the shape a truncated response
     * or a dying gateway leaves — was answered as a successful empty read.
     */
    @Test
    fun `a truncated array body is not reported as an empty list`() {
        serve(200, """[{"id":"k1"},""")

        val result = getArray("/api/keys")

        assertTrue(
            "a 200 with an unterminated array must not parse as an empty list",
            result !is ArrayResult.Ok,
        )
    }

    /**
     * A route that moved from a list to a detail shape answers 200 with an
     * object; reading it as an empty list hides the drift completely.
     */
    @Test
    fun `an object body on a list route is not reported as an empty list`() {
        serve(200, """{"keys":[]}""")

        val result = getArray("/api/keys")

        assertTrue(
            "a 200 with an object body must not parse as an empty list",
            result !is ArrayResult.Ok,
        )
    }

    /** The empty answer is still the empty list: a blank body is a real read. */
    @Test
    fun `a blank body is still an empty list`() {
        serve(200, "")

        val result = getArray("/api/keys")

        assertTrue(result is ArrayResult.Ok)
        assertEquals(0, (result as ArrayResult.Ok).items.length())
    }

    /** A complete array still reads as its rows — the fix must not overcorrect. */
    @Test
    fun `a complete array still reads as its rows`() {
        serve(200, """[{"id":"k1"},{"id":"k2"}]""")

        val result = getArray("/api/keys")

        assertTrue(result is ArrayResult.Ok)
        assertEquals(2, (result as ArrayResult.Ok).items.length())
    }
}