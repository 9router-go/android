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
 * What a 2xx that is not a JSON object reports.
 *
 * Every detail route — one request's payload, settings, plans, headroom —
 * reads through [ApiClient.get], which used to parse a 2xx body with
 * `runCatching { JSONObject(text) }.getOrElse { JSONObject() }` and answer
 * [ApiClient.Result.Ok] with every field absent: the screens drew an all-
 * empty detail sheet or a defaulted settings card over a gateway whose
 * answer was broken, and nothing told that apart from a real empty read.
 *
 * No request leaves the device: [ApiClient.baseUrl] resolves through
 * [GatewayConfig]'s preferences, which are pointed at a one-connection
 * loopback listener for the duration of each test — the pattern
 * [ApiClientArrayTest] uses, because the module has no mock-web-server
 * dependency and none is available offline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiClientObjectTest {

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

    private fun get(path: String): ApiClient.Result =
        runBlocking { ApiClient(app).get(path) }

    /**
     * The defect: a 200 that stops mid-object — the shape a truncated
     * response or a dying gateway leaves — was answered as a successful
     * empty read.
     */
    @Test
    fun `a truncated object body is not reported as an empty object`() {
        serve(200, """{"id":"k1",""")

        val result = get("/api/plans/x")

        assertTrue(
            "a 200 with an unterminated object must not parse as an empty object",
            result !is ApiClient.Result.Ok,
        )
    }

    /**
     * A route that moved from a detail shape to a list answers 200 with an
     * array; reading it as an all-absent object hides the drift completely.
     */
    @Test
    fun `an array body on an object route is not reported as an empty object`() {
        serve(200, """[{"id":"k1"}]""")

        val result = get("/api/plans/x")

        assertTrue(
            "a 200 with an array body must not parse as an empty object",
            result !is ApiClient.Result.Ok,
        )
    }

    /** An error page a middlebox substituted answers 200; it is not a read. */
    @Test
    fun `a substituted error page is not reported as an empty object`() {
        serve(200, "<html>gateway login required</html>")

        val result = get("/api/plans/x")

        assertTrue(
            "a 200 with an HTML body must not parse as an empty object",
            result !is ApiClient.Result.Ok,
        )
    }

    /** The empty answer is still the empty object: a blank body is a real read. */
    @Test
    fun `a blank body is still an empty object`() {
        serve(200, "")

        val result = get("/api/plans/x")

        assertTrue(result is ApiClient.Result.Ok)
        assertEquals(0, (result as ApiClient.Result.Ok).body.length())
    }

    /**
     * The OpenAI-shaped error envelope names the reason, not the braces.
     *
     * The tunnel safety gate and a few other refuses answer
     * `{"error":{"message":"login is required before exposing the gateway"}}`.
     * `optString` on the object value returns the stringified object, and the
     * nested-message branch that read it properly was dead code: the operator
     * got the raw JSON in the snackbar instead of the sentence to act on.
     */
    @Test
    fun `the OpenAI-shaped error envelope names the reason, not the braces`() {
        serve(403, """{"error":{"message":"login is required before exposing the gateway"}}""")

        val result = get("/api/tunnel/status")

        assertTrue("a 403 is a Refused", result is ApiClient.Result.Refused)
        assertEquals(
            "login is required before exposing the gateway",
            (result as ApiClient.Result.Refused).message,
        )
    }

    /** A complete object still reads as its fields — the fix must not overcorrect. */
    @Test
    fun `a complete object still reads as its fields`() {
        serve(200, """{"id":"k1","name":"key"}""")

        val result = get("/api/plans/x")

        assertTrue(result is ApiClient.Result.Ok)
        val body = (result as ApiClient.Result.Ok).body
        assertEquals("k1", body.optString("id"))
        assertEquals("key", body.optString("name"))
    }
}