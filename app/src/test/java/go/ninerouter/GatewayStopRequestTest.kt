package go.ninerouter.app

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * What ends a stop request sent to a gateway that is not draining.
 *
 * [GatewayService] wrapped the request in `get(8, SECONDS)` while the request
 * itself carried connectTimeout 3000 + readTimeout 5000 - the same 8 s, so the
 * outer wait expired at the instant the socket read was going to time out. The
 * future was never cancelled and the caller always took the
 * `TimeoutException` branch, then `destroy()`d a gateway that was mid-drain:
 * SIGKILL in the middle of a SQLite write, which is the cut the graceful stop
 * exists to prevent.
 *
 * The budget pair is asserted here as numbers, and the request itself is
 * driven against a `ServerSocket` that accepts and never answers, so the
 * read timeout - not the caller's wait - is what the suite proves ends it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayStopRequestTest {

    /** Every unique directory this class made, deleted in [tearDown]. */
    private val made = mutableListOf<File>()

    /**
     * The two token files the gateway writes on its first boot, so the request
     * derives a real token rather than returning early on an empty one.
     */
    private fun dataDir(): File {
        val dir = File(
            RuntimeEnvironment.getApplication().cacheDir,
            "gwstop-${System.nanoTime()}",
        )
        File(dir, "auth").mkdirs()
        File(dir, "machine-id").writeText("0123456789abcdef")
        File(dir, "auth/cli-secret").writeText(
            "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
        )
        made += dir
        return dir
    }

    @After
    fun tearDown() {
        made.forEach { it.deleteRecursively() }
        made.clear()
    }

    @Test
    fun `the caller's budget outlasts the request's own timeouts`() {
        assertTrue(
            "the outer wait was the same 8 s as connect + read, so it expired at the " +
                "instant the read timeout was going to and never let the request answer",
            GatewayStop.STOP_BUDGET_MS >
                GatewayStop.CONNECT_TIMEOUT_MS + GatewayStop.READ_TIMEOUT_MS,
        )
    }

    @Test
    fun `a gateway that accepts and never answers is ended by its own read timeout`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val workers: ExecutorService = Executors.newSingleThreadExecutor()
        workers.submit { runCatching { server.accept() } }
        try {
            val started = System.currentTimeMillis()
            val answered = GatewayStop.request(
                dataDir(),
                "127.0.0.1",
                server.localPort,
                connectTimeout = 300,
                readTimeout = 700,
            )
            val elapsed = System.currentTimeMillis() - started

            assertFalse(
                "a gateway that never answered must not be reported as acknowledged",
                answered,
            )
            assertTrue(
                "the request took $elapsed ms, which is less than its own read timeout: " +
                    "it was ended by something other than the read",
                elapsed >= 700,
            )
            assertTrue(
                "the request took $elapsed ms against a caller budget of " +
                    "${GatewayStop.STOP_BUDGET_MS} ms: the outer wait cut it, which is the " +
                    "branch that destroys a gateway mid-drain",
                elapsed < GatewayStop.STOP_BUDGET_MS,
            )
        } finally {
            server.close()
            workers.shutdownNow()
        }
    }
}