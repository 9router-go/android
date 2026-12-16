package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a tunnel call reports when the gateway answers with a body no reader can use.
 *
 * `call` mapped [ApiClient.Result.Unreadable] onto
 * [TunnelApiClient.Result.Unreachable], so a 200 whose body was truncated - an
 * answer the gateway did give - was painted as "the gateway could not be
 * reached": the operator restarts a gateway that was already up, and the
 * screen cannot name the thing that is actually broken. `status()` in the same
 * file already keeps the two apart (it reports the unreadable reason as the
 * tunnel's own error), which is the split this test pins.
 *
 * Same raw loopback [ServerSocket] harness as [DashboardLoginLockoutTest] and
 * [ApiClientRedirectTest]: no mock-web-server dependency, and the claim here
 * is about one answer shape.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TunnelApiClientUnreadableTest {
    private lateinit var app: Context
    private lateinit var server: ServerSocket
    private lateinit var executor: ExecutorService
    private var acceptLoop = true

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
    }

    @After
    fun tearDown() {
        acceptLoop = false
        server.close()
        executor.shutdownNow()
        // Leave the production defaults behind: these preferences are shared
        // with every other test class in this JVM.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    private val port: Int get() = server.localPort

    /** Answers one request with [code] and [body], then keeps listening. */
    private fun serve(code: Int, body: String) {
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    drain(sock)
                    val bytes = body.toByteArray()
                    sock.getOutputStream().write(
                        ("HTTP/1.1 $code X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n").toByteArray() + bytes,
                    )
                }
            }
        }
    }

    private fun drain(sock: Socket) {
        val inb = sock.getInputStream()
        // Read until the headers end; the body length is declared but a single
        // small request fits the first packet anyway.
        val buf = StringBuilder()
        while (!buf.contains("\r\n\r\n")) {
            val c = inb.read()
            if (c < 0) break
            buf.append(c.toChar())
        }
    }

    private fun disable(): TunnelApiClient.Result = runBlocking {
        withContext(Dispatchers.IO) { TunnelApiClient(app).disable() }
    }

    /**
     * A 200 whose body is truncated is an unreadable answer, not a dead gateway.
     *
     * [TunnelApiClient.Result.Unreachable] is what every caller reads as
     * "start the gateway first"; the gateway was up and answered here.
     */
    @Test
    fun `an unreadable tunnel answer is not reported as an unreachable gateway`() {
        serve(200, "{\"success\": tru")
        GatewayConfig(app).port = "$port"
        val result = disable()
        assertTrue(
            "a 200 with a truncated body came back as $result",
            result !is TunnelApiClient.Result.Unreachable,
        )
    }

    /**
     * The unreadable answer is its own variant, and it carries what the body had.
     *
     * The variant is what lets a caller draw the reason instead of the
     * "start the gateway first" sentence [TunnelApiClient.Result.Unreachable]
     * means everywhere.
     */
    @Test
    fun `an unreadable tunnel answer is its own variant carrying the body`() {
        serve(200, "{\"success\": tru")
        GatewayConfig(app).port = "$port"
        val result = disable()
        assertTrue(
            "a 200 with a truncated body came back as $result",
            result is TunnelApiClient.Result.Unreadable,
        )
        val variant = result as TunnelApiClient.Result.Unreadable
        assertTrue(
            "the reason does not name the answer it got: ${variant.reason}",
            variant.reason.contains("HTTP 200") && variant.reason.contains("success"),
        )
    }
}