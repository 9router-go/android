package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The readiness probe must leave the caller's thread.
 *
 * `HttpURLConnection` blocks, and a caller inside a fragment's
 * `lifecycleScope.launch` is on the main thread, where Android refuses the call
 * with `NetworkOnMainThreadException`. Caught and read as "no answer", that
 * turned a readiness wait into a 20-second stall followed by "the gateway did
 * not come up" about a gateway that was answering the whole time.
 *
 * Asserting the verdict alone would not catch it: a refused connection and a
 * refused thread both answer `false`. What distinguishes them is whether the
 * call went through a dispatcher at all, which is what this pins.
 *
 * The port is pinned to one this test binds and closes, so nothing here
 * depends on the machine's own gateway (AGENTS.md §7: tests are deterministic
 * and offline). The default port 20130 is exactly what a dev box has a live
 * 9router-go listening on: against it the dispatch reaches a real HTTP
 * answer, and a verdict assertion would pass here and fail in CI for the
 * wrong reason. `DashboardWaiterDetachTest` pins its closed port the same way.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayProbeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Counts how many times the work was handed to it. */
    private class CountingDispatcher : CoroutineDispatcher() {
        val dispatches = AtomicInteger(0)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches.incrementAndGet()
            block.run()
        }
    }

    @Test
    fun `the health probe is dispatched through the given dispatcher`() =
        kotlinx.coroutines.runBlocking {
            // A port this test binds and closes, so the probe dials a dead one
            // instead of whatever listens on this machine's default (20130).
            val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val deadPort = closed.localPort
            closed.close()
            GatewayConfig(context).apply {
                host = "127.0.0.1"
                port = deadPort.toString()
            }

            val dispatcher = CountingDispatcher()

            GatewayProbe.answers(
                context = context,
                dispatcher = dispatcher,
            )

            // The verdict is deliberately not asserted: the probe now reaches
            // only the closed port this test pinned, so a verdict would say
            // nothing about the dispatcher. What it does say is whether the
            // call went through the dispatcher instead of running on the
            // caller's thread.
            assertEquals(
                "the probe has to run off the caller's thread",
                1,
                dispatcher.dispatches.get(),
            )
        }

    /**
     * A probe that throws must leave a line about it.
     *
     * The catch answers `false`, and a refused connection and a thrown
     * exception are the same `false`. A dashboard waiter that then burns its
     * 20 s budget used to finish with nothing anywhere saying the probe threw,
     * which is the one diagnosis its class doc promises. The warning names the
     * URL dialled, so the line says *which* probe failed and on what port.
     */
    @Test
    fun `a probe that throws writes the warning to app log`() {
        // Same closed port as above: the probe dials a dead one rather than
        // whatever listens on this machine's default (20130), which would make
        // the throwable this test is for unreachable.
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val deadPort = closed.localPort
        closed.close()
        GatewayConfig(context).apply {
            host = "127.0.0.1"
            port = deadPort.toString()
        }
        val log = AppLog.logFile(context.filesDir).apply { delete() }
        AppLog.install(context.filesDir)

        val answers = GatewayProbe.answersBlocking(context)

        assertFalse("a closed port answers no health probe", answers)
        // A file that was never written is the defect's own shape: nothing
        // anywhere named the throwable, so there is no file to read.
        val lines = if (log.exists()) log.readLines() else emptyList()
        assertTrue(
            "app.log must name the URL the probe dialled when it threw: $lines",
            lines.any { it.contains("GatewayProbe") && it.contains(":$deadPort") },
        )
        log.delete()
    }

    /**
     * A gateway that answers `health` with an error status is not a gateway
     * that did not answer.
     *
     * A booted process with a failed dependency answers 500, and the probe
     * answered `false` — the same verdict a closed port answers, so the
     * dashboard told the operator "the gateway did not answer on <url>"
     * about a gateway that answered. The probe must report the status code
     * the gateway gave, which is the only thing that separates the two
     * falses; the readiness verdict itself stays strict: 500 is not ready.
     */
    @Test
    fun `an answered health error reports the code the gateway gave`() {
        // A port this test binds, so nothing depends on the dev box's own
        // gateway (AGENTS.md §7: tests are deterministic and offline).
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        GatewayConfig(context).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
        val serving = answerHealthThread(server, "500 Internal Server Error")
        try {
            assertEquals(
                "the probe collapsed an answered 500 into the no-answer verdict",
                500,
                GatewayProbe.statusBlocking(context),
            )
            assertFalse(
                "500 is not a ready gateway: the readiness verdict stays strict",
                GatewayProbe.answersBlocking(context),
            )
        } finally {
            server.close()
            serving.interrupt()
        }
    }

    /** Answers every accepted connection's health request with [statusLine]. */
    private fun answerHealthThread(server: ServerSocket, statusLine: String) = Thread {
        try {
            while (!Thread.currentThread().isInterrupted) {
                server.accept().use { socket ->
                    socket.getInputStream().bufferedReader().let { reader ->
                        // Drain the request head; the body is not used.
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

    @After
    fun leaveTheGatewayPortAsItWas() {
        // The preferences are shared with every test class in this JVM, so the
        // dead port this class pinned must not outlive it.
        GatewayConfig(context).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }
}
