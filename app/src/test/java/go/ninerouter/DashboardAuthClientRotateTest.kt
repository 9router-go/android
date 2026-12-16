package go.ninerouter.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import go.ninerouter.app.DashboardAuthClient.Result
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a password rotation answers when the gateway refuses it for a reason
 * that is not the password.
 *
 * `rotate()` used to map every non-2xx to `Rejected`, three lines below a
 * comment promising the opposite: a rotation attempted on an SSO-only or
 * transport-gated gateway, or while the gateway has the client banned, reported
 * "the password is wrong" — which sends the operator to retype a credential
 * that was right. [go.ninerouter.app.DashboardAuthClient.login] already makes
 * the split with `LoginResult.Forbidden`; the rotation now has it too.
 *
 * A raw loopback [ServerSocket] rather than a test HTTP library, the same way
 * TelegramClientTest does it: the module has no mock-web-server dependency, and
 * the claims here are about status codes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardAuthClientRotateTest {

    private lateinit var server: ServerSocket
    private lateinit var executor: java.util.concurrent.ExecutorService
    private var acceptLoop = true

    @Before
    fun startServer() {
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
    }

    @After
    fun stopServer() {
        acceptLoop = false
        server.close()
        executor.shutdownNow()
    }

    private val port: Int get() = server.localPort

    /** Answers one request with [code] and [reply], then keeps listening. */
    private fun serve(code: Int, reply: String) {
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    drain(sock)
                    val bytes = reply.toByteArray()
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

    @Test
    fun `a 403 rotation is reported as forbidden rather than a wrong password`() = runTest {
        serve(403, """{"error":"login required"}""")
        GatewayConfig(org.robolectric.RuntimeEnvironment.getApplication()).port = "$port"
        val result = withContext(Dispatchers.IO) {
            DashboardAuthClient(org.robolectric.RuntimeEnvironment.getApplication())
                .changePassword("hunter2", "new-password")
        }
        assertTrue("403 came back as $result", result is Result.Forbidden)
        assertTrue((result as Result.Forbidden).message.contains("login required"))
    }

    /**
     * The OpenAI-shaped envelope too, not only the plain one: the gateway
     * answers some refuses `{"error":{"message":"..."}}`, and `optString` used
     * to stringify that object, so the operator read the literal braces.
     */
    @Test
    fun `a nested error envelope names its reason on a rotation refusal`() = runTest {
        serve(403, """{"error":{"message":"login required"}}""")
        GatewayConfig(org.robolectric.RuntimeEnvironment.getApplication()).port = "$port"
        val result = withContext(Dispatchers.IO) {
            DashboardAuthClient(org.robolectric.RuntimeEnvironment.getApplication())
                .changePassword("hunter2", "new-password")
        }
        assertTrue("403 came back as $result", result is Result.Forbidden)
        assertEquals(
            "login required",
            (result as Result.Forbidden).message,
        )
    }

    @Test
    fun `a 429 rotation is reported as forbidden rather than a wrong password`() = runTest {
        serve(429, """{"error":"too many attempts"}""")
        GatewayConfig(org.robolectric.RuntimeEnvironment.getApplication()).port = "$port"
        val result = withContext(Dispatchers.IO) {
            DashboardAuthClient(org.robolectric.RuntimeEnvironment.getApplication())
                .changePassword("hunter2", "new-password")
        }
        assertTrue("429 came back as $result", result is Result.Forbidden)
    }

    @Test
    fun `a 401 rotation is still a wrong password`() = runTest {
        serve(401, """{"error":"invalid password"}""")
        GatewayConfig(org.robolectric.RuntimeEnvironment.getApplication()).port = "$port"
        val result = withContext(Dispatchers.IO) {
            DashboardAuthClient(org.robolectric.RuntimeEnvironment.getApplication())
                .changePassword("hunter2", "new-password")
        }
        assertTrue("401 came back as $result", result is Result.Rejected)
    }
}