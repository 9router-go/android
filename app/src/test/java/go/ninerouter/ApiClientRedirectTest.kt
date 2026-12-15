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
 * What a redirect answers, and where the app stops dialling.
 *
 * The gateway redirects page routes to /login and SSO routes to an external
 * IdP. OkHttp follows redirects by default, so a caller that reached a page
 * route followed the 302 to /login and reported the followed 200 HTML as
 * [ApiClient.Result.Unreadable] - "HTTP 200 with an unparseable body", the
 * wrong diagnosis of "login required" - and a cross-host redirect carried the
 * `x-9r-cli-token` header every token-attaching method sets to the redirect
 * target, which for an IdP is a third party that never needed it. The app
 * never follows a redirect: a 3xx is answered as a refusal naming the target,
 * and the second request never leaves the device.
 *
 * The listener counts the requests it answers, so "the redirect was not
 * followed" is an observation, not an assumption. Base URL through
 * [GatewayConfig]'s preferences, the way [ApiClientArrayTest] does it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiClientRedirectTest {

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
     * Answers the first request with a 302 to /login and every later one with
     * a 200 login page — the shape a gateway's own page-route guard produces.
     */
    private fun serveRedirectThenLoginPage() {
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
                    val reply: ByteArray =
                        if (seen == 1) {
                            ("HTTP/1.1 302 Found\r\n" +
                                "Location: /login\r\n" +
                                "Content-Length: 0\r\n" +
                                "Connection: close\r\n\r\n").toByteArray()
                        } else {
                            val page = "<html><body>login</body></html>".toByteArray()
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/html\r\n" +
                                "Content-Length: ${page.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray() + page
                        }
                    out.write(reply)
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
     * The defect, both halves: the 302 was followed to /login and the
     * followed 200 HTML was reported as an unparseable body - and the second
     * request reached the server at all.
     */
    @Test
    fun `a 302 is answered refused and the redirect is never followed`() {
        serveRedirectThenLoginPage()

        val result = get("/agents")

        val refused = result as? ApiClient.Result.Refused
        assertTrue(
            "a 302 must answer Refused, not ${result}",
            refused != null && refused.code == 302,
        )
        assertTrue(
            "a refusal must say the app does not follow redirects: ${refused?.message}",
            refused!!.message.contains("never follows a redirect"),
        )
        assertEquals(
            "the server must never receive the second request",
            1,
            requests.get(),
        )
    }
}