package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the per-key spend read answers when the gateway refuses it.
 *
 * The read used to map every failure to [UsageByKey.empty]: a 401 from a stale
 * CLI token (the data directory moved and regenerated the machine id the token
 * derives from), a refusal, an unreadable body — all the same "no spend" card,
 * over a gateway that had in fact refused the question. The card drew rows with
 * no spend line, which reads as "nothing was spent" rather than "nobody knows".
 *
 * `null` is the answer now, and the rows state it. Empty is kept for a 404
 * alone: a gateway older than the route is the one gateway that genuinely has
 * no per-key spend to report.
 *
 * The listener is a raw [ServerSocket] on loopback, the way
 * [TelegramClientTest] does it: the module has no mock-web-server dependency
 * and none is available offline. [GatewayConfig] is pointed at its port for the
 * duration of the call, because [ApiClient] resolves its base URL from the
 * preferences per call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsageByApiKeyReadTest {

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var executor: ExecutorService

    /** Answers one request with [code] and [body], the way a gateway would. */
    private fun answer(code: Int, reason: String, body: String): Int {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val live = server.localPort
        executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                server.use { sock ->
                    val conn = sock.accept()
                    conn.use { c ->
                        BufferedReader(InputStreamReader(c.getInputStream())).let { r ->
                            while (true) {
                                val line = r.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                        }
                        val bytes = body.toByteArray()
                        val out = c.getOutputStream()
                        out.write(
                            ("HTTP/1.1 $code $reason\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(),
                        )
                        out.write(bytes)
                        out.flush()
                    }
                }
            } catch (_: Exception) {
                // The test hung up: nothing to answer.
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = live.toString()
        }
        return live
    }

    @Test
    fun `a refused usage read reports unanswered rather than an empty spend set`(): Unit = runBlocking {
        // The stale-CLI-token answer, which is the 401 the issue reports: the
        // gateway is up and answering, and it refused this read.
        answer(401, "Unauthorized", """{"error":"unauthorized"}""")

        val usage = DashboardApi(app).usageByApiKey("24h")

        // Not an empty UsageByKey: a card of zeroes over a gateway that
        // refused is the defect, and it looks exactly like a gateway with no
        // per-key spend.
        assertNull(
            "a 401 must report the read as unanswered, got $usage",
            usage,
        )
        executor.shutdownNow()
    }

    @Test
    fun `a 404 is the one failure that reads as no spend`(): Unit = runBlocking {
        // A gateway older than the route reports it absent, which really does
        // mean there is no per-key spend to draw. This is the case that keeps
        // [UsageByKey.empty].
        answer(404, "Not Found", "404 page not found")

        val usage = DashboardApi(app).usageByApiKey("24h")

        check(usage != null && usage.rows.isEmpty()) {
            "a 404 must read as an empty spend set, got $usage"
        }
        executor.shutdownNow()
    }
}