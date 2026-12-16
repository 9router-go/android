package go.ninerouter.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import go.ninerouter.app.DashboardAuthClient.LoginResult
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
import org.robolectric.annotation.Config

/**
 * What a sign-in answers when the gateway has the client banned.
 *
 * The gateway bans a client by IP after repeated failed logins
 * (`HandleAuthLogin`: `auth.LoginLocked` → `writeLoginLocked`, 429 with
 * `Retry-After`), and `rotate()` already reports that as
 * [LoginResult.Forbidden] together with the 403 SSO / transport gates.
 * `login()` did not: a 429 fell through to the `else` branch and was
 * reported as [LoginResult.Rejected], which its own contract defines as
 * "the password is wrong". The one caller — `DashboardFragment`'s
 * auto-login — drops the stored dashboard password on Rejected, so a
 * gateway-wide lockout (another device, the operator's own browser, or
 * the phone's earlier attempts) wiped a password that was correct, and
 * the ban the socket test below answers with expires on its own.
 *
 * Same raw loopback [ServerSocket] harness as
 * [DashboardAuthClientRotateTest]: no mock-web-server dependency, and
 * the claim here is about one status code.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DashboardLoginLockoutTest {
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
    private fun serve(code: Int, reply: String, extraHeaders: String = "") {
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
                            extraHeaders +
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

    /**
     * A 429 sign-in is reported as forbidden rather than a wrong password.
     *
     * [LoginResult.Rejected] is what makes the auto-login caller drop the
     * stored password, and a lockout is not a wrong password.
     */
    @Test
    fun `a 429 login is reported as forbidden rather than a wrong password`() = runTest {
        serve(429, """{"error":"Too many failed attempts. Try again in 30s.","retryAfter":30}""")
        GatewayConfig(org.robolectric.RuntimeEnvironment.getApplication()).port = "$port"
        val result = withContext(Dispatchers.IO) {
            DashboardAuthClient(org.robolectric.RuntimeEnvironment.getApplication())
                .login("hunter2")
        }
        assertTrue("429 came back as $result", result is LoginResult.Forbidden)
        assertTrue(
            "the lockout sentence was not surfaced: " +
                (result as LoginResult.Forbidden).message,
            result.message.contains("Too many failed attempts"),
        )
    }

    /** A 401 sign-in is still the wrong password — the split is not a blanket refusal. */
    @Test
    fun `a 401 login is still a wrong password`() = runTest {
        serve(401, """{"error":"Invalid password. 4 attempt(s) left before lockout."}""")
        GatewayConfig(org.robolectric.RuntimeEnvironment.getApplication()).port = "$port"
        val result = withContext(Dispatchers.IO) {
            DashboardAuthClient(org.robolectric.RuntimeEnvironment.getApplication())
                .login("hunter2")
        }
        assertTrue("401 came back as $result", result is LoginResult.Rejected)
        assertTrue(
            (result as LoginResult.Rejected).message.contains("Invalid password"),
        )
    }

    /** A 403 sign-in keeps the transport / SSO-gate mapping it already had. */
    @Test
    fun `a 403 login is still forbidden with the gateway's reason`() = runTest {
        serve(403, """{"error":"Dashboard access via tunnel is disabled"}""")
        GatewayConfig(org.robolectric.RuntimeEnvironment.getApplication()).port = "$port"
        val result = withContext(Dispatchers.IO) {
            DashboardAuthClient(org.robolectric.RuntimeEnvironment.getApplication())
                .login("hunter2")
        }
        assertTrue("403 came back as $result", result is LoginResult.Forbidden)
        assertTrue(
            (result as LoginResult.Forbidden).message
                .contains("tunnel is disabled"),
        )
    }

    /**
     * A lockout carries the wait the gateway named, so a caller can draw the
     * countdown instead of a static sentence.
     *
     * The gateway answers the lockout with `Retry-After` and the same value in
     * the body's `retryAfter`; dropping it leaves the login form with nothing
     * to count down from.
     */
    @Test
    fun `a lockout carries the retry-after seconds out of the answer`() = runTest {
        serve(
            429,
            """{"error":"Too many failed attempts. Try again in 37s.","retryAfter":37}""",
            extraHeaders = "Retry-After: 37\r\n",
        )
        GatewayConfig(org.robolectric.RuntimeEnvironment.getApplication()).port = "$port"
        val result = withContext(Dispatchers.IO) {
            DashboardAuthClient(org.robolectric.RuntimeEnvironment.getApplication())
                .login("hunter2")
        }
        assertTrue("429 came back as $result", result is LoginResult.Forbidden)
        assertEquals(
            "the retry-after countdown was dropped",
            37,
            (result as LoginResult.Forbidden).retryAfterSeconds,
        )
    }

    /** The body's retryAfter stands in when the header is absent. */
    @Test
    fun `the body retry-after stands in without the header`() = runTest {
        serve(429, """{"error":"Too many failed attempts. Try again in 41s.","retryAfter":41}""")
        GatewayConfig(org.robolectric.RuntimeEnvironment.getApplication()).port = "$port"
        val result = withContext(Dispatchers.IO) {
            DashboardAuthClient(org.robolectric.RuntimeEnvironment.getApplication())
                .login("hunter2")
        }
        assertTrue("429 came back as $result", result is LoginResult.Forbidden)
        assertEquals(
            "the body's retryAfter was not read",
            41,
            (result as LoginResult.Forbidden).retryAfterSeconds,
        )
    }
}