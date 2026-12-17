package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a read answers when the connect dies once.
 *
 * A restarting gateway holds the port closed between the old child's exit
 * and the new child's bind (GatewayService stop/start in the same
 * process): the listener accepts and closes the first connection with no
 * answer, and `ApiClient.call` turned that single IOException into
 * [ApiClient.Result.Unreachable] - "the gateway did not answer" in a
 * snackbar, over a gateway that answered a second later. A GET is
 * idempotent: replaying it after the connect died is safe, because no
 * write the gateway acted on was lost. post/put/delete stay single-shot,
 * because a replay could double an operation.
 *
 * The listener counts the requests it answers, so "the retry happened"
 * and "the retry did not happen" are observations, not assumptions. No
 * request leaves the device: the loopback listener of
 * [ApiClientObjectTest]'s pattern, with [GatewayConfig]'s preferences
 * pointed at it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiClientRetryTest {

    private lateinit var app: Context
    private lateinit var server: ServerSocket
    private lateinit var executor: ExecutorService
    private var acceptLoop = true
    private val requests = AtomicInteger()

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

    /**
     * Reads the request to its blank line, then closes the socket with no
     * answer on the first connection and serves [code] [reply] on every
     * later one - the restart-window shape.
     */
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
                    val seen = requests.incrementAndGet()
                    val out = sock.getOutputStream()
                    val bytes = reply.toByteArray()
                    if (seen == 1) {
                        // The restart window: the connection was accepted,
                        // nothing was answered.
                        return@use
                    }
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

    /** The defect: one died connect answered Unreachable, with no second call. */
    @Test
    fun `a read is retried once when the connect dies before the answer`() {
        serve(200, """{"ok":true}""")

        val result = runBlocking { ApiClient(app).get("/api/version") }

        assertTrue(
            "a GET whose first connect died must be answered, not ${result}",
            result is ApiClient.Result.Ok,
        )
        assertTrue((result as ApiClient.Result.Ok).body.optBoolean("ok"))
        assertEquals("the read must run exactly twice", 2, requests.get())
    }

    /** A write is not replayed: the second request must never leave. */
    @Test
    fun `a write is not replayed when the connect dies`() {
        serve(200, """{"ok":true}""")

        val result = runBlocking { ApiClient(app).post("/api/version") }

        assertTrue(
            "a POST stays single-shot even with the listener answering later",
            result is ApiClient.Result.Unreachable,
        )
        assertEquals("the write must run exactly once", 1, requests.get())
    }
}