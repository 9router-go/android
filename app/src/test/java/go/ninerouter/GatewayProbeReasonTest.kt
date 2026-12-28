package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The readiness verdict must carry its reason, not just its bit.
 *
 * [GatewayProbe.statusBlocking] answers `Int?`: the code the gateway gave, or
 * null for "no answer" — and null is every no-answer at once. A gateway whose
 * port is closed (a `ConnectException` naming the refusal) and a gateway that
 * accepted the connection and never answered (a `SocketTimeoutException`
 * naming the timeout) are the same null, so a dashboard error view and the
 * Settings database stop/start gate paint the same "did not come up" for two
 * failures an operator fixes differently. The throwable is the only record of
 * which false it was, and it goes to the log, not to the caller.
 *
 * [GatewayProbe.probeBlocking] is the sealed form: [GatewayProbe.ProbeResult.Up]
 * for a 200, [GatewayProbe.ProbeResult.Refused] for the code a booted gateway
 * answered with, and [GatewayProbe.ProbeResult.Unanswered] whose reason names
 * the failure — the refusal or the timeout — instead of swallowing it. The
 * boolean forms stay for the two thread owners that document why they need
 * one bit.
 *
 * The ports are pinned to loopback sockets this class binds, so nothing here
 * depends on the machine's own gateway (AGENTS.md §7: tests are deterministic
 * and offline).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayProbeReasonTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun leaveTheGatewayPortAsItWas() {
        // The preferences are shared with every test class in this JVM.
        GatewayConfig(context).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    private fun pointAt(port: Int) {
        GatewayConfig(context).apply {
            host = "127.0.0.1"
            this.port = port.toString()
        }
    }

    /**
     * The defect's first case: a booted process with a failed dependency
     * answers 500. The verdict must be a refusal carrying the code, not the
     * same bit a closed port answers.
     */
    @Test
    fun `an answered health error is a refusal carrying the code`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        pointAt(server.localPort)
        val serving = answerHealthThread(server, "500 Internal Server Error")
        try {
            val result = GatewayProbe.probeBlocking(context)
            assertEquals(
                "an answered 500 must be Refused(500), not $result",
                GatewayProbe.ProbeResult.Refused(500),
                result,
            )
        } finally {
            server.close()
            serving.interrupt()
        }
    }

    /** A 200 is the up verdict, and the boolean form stays in step. */
    @Test
    fun `an answered 200 is up and the boolean form stays`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        pointAt(server.localPort)
        val serving = answerHealthThread(server, "200 OK")
        try {
            assertEquals(GatewayProbe.ProbeResult.Up, GatewayProbe.probeBlocking(context))
            assertTrue("200 must still answer true", GatewayProbe.answersBlocking(context))
        } finally {
            server.close()
            serving.interrupt()
        }
    }

    /**
     * The defect's second case: a closed port. The reason must name the
     * refusal — the `ConnectException` — instead of the bare null every
     * no-answer used to collapse into.
     */
    @Test
    fun `a closed port is unanswered naming the refusal`() {
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val deadPort = closed.localPort
        closed.close()
        pointAt(deadPort)

        val result = GatewayProbe.probeBlocking(context)
        assertTrue("a closed port must be Unanswered, not $result", result is GatewayProbe.ProbeResult.Unanswered)
        val reason = (result as GatewayProbe.ProbeResult.Unanswered).reason
        assertTrue(
            "the reason must name the refusal, got: $reason",
            reason.contains("ConnectException") || reason.contains("refused", ignoreCase = true),
        )
    }

    /**
     * The defect's third case: a socket that accepts and never answers. The
     * read budget expires into a timeout, and the reason must name it — the
     * two no-answers an operator sees are a dead port and a wedged one.
     */
    @Test
    fun `a hanging socket is unanswered naming the timeout`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        pointAt(server.localPort)
        // Accept one connection, drain its request head, then hold the socket
        // open without ever writing a response: the probe's read budget is the
        // only thing that ends the attempt.
        val holder = Thread {
            runCatching {
                server.accept().use { socket ->
                    socket.getInputStream().bufferedReader().let { reader ->
                        var line = reader.readLine()
                        while (!line.isNullOrEmpty()) line = reader.readLine()
                    }
                    Thread.sleep(3_000)
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val result = GatewayProbe.probeBlocking(context)
            assertTrue("a hanging socket must be Unanswered, not $result", result is GatewayProbe.ProbeResult.Unanswered)
            val reason = (result as GatewayProbe.ProbeResult.Unanswered).reason
            assertTrue(
                "the reason must name the timeout, got: $reason",
                reason.contains("SocketTimeoutException") || reason.contains("timed out", ignoreCase = true),
            )
        } finally {
            server.close()
            holder.interrupt()
        }
    }

    /** Answers every accepted connection's health request with [statusLine]. */
    private fun answerHealthThread(server: ServerSocket, statusLine: String) = Thread {
        try {
            while (!Thread.currentThread().isInterrupted) {
                server.accept().use { socket ->
                    socket.getInputStream().bufferedReader().let { reader ->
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