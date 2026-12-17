package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
 * What the usage-ledger export read answers.
 *
 * `GET /api/usage/export` streams the ledger itself — CSV or JSON, the
 * gateway's own formatting — and no app code called it: the usage card read
 * aggregates only, so a year of traffic could not leave the phone except
 * through the dashboard. [DashboardApi.exportUsage] runs the read on the
 * existing [ApiClient.download] streaming plumbing and hands the bytes to a
 * sink, the way the database export does: buffering a year of rows in the
 * heap to hand a screen a String is the shape that plumbing exists to avoid.
 *
 * No request leaves the device: the base URL resolves through
 * [GatewayConfig]'s preferences, pointed at a one-connection loopback
 * listener, the way [ApiClientDownloadTest] does it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsageExportTest {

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
    private fun serve(code: Int, reply: String, contentType: String = "text/csv") {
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
                        ("HTTP/1.1 $code ${if (code == 200) "OK" else "Internal Server Error"}\r\n" +
                            "Content-Type: $contentType\r\n" +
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

    /**
     * The route is the gateway's: the URL names `/api/usage/export` and carries
     * the format and period as query values, so a pinned string here and the
     * read that uses it cannot drift apart.
     */
    @Test
    fun `the export url names the gateway's export route`() {
        assertEquals(
            "/api/usage/export?format=csv&period=7d",
            DashboardApi.usageExportUrl("csv", "7d"),
        )
    }

    /** The defect: there was no export read at all — the card had only aggregates. */
    @Test
    fun `the export read streams the gateway's csv to the sink`() {
        val csv = "timestamp,model,prompt_tokens,completion_tokens\n" +
            "2026-12-17T10:00:00Z,gpt-5,120,340\n"
        serve(200, csv)
        val sink = ByteArrayOutputStream()
        val result = runBlocking {
            DashboardApi(app).exportUsage("csv", "7d") { input -> input.copyTo(sink) }
        }
        assertTrue("a 200 must answer Ok, not $result", result is ApiClient.Result.Ok)
        assertEquals(csv, sink.toString("UTF-8"))
    }

    /**
     * The refusal is the gateway's own sentence, not a bare code: a window
     * with no rows, a stale token, an unreadable body — each says why.
     */
    @Test
    fun `a refused export carries the gateway's reason`() {
        serve(500, """{"error":"usage export failed: ledger is closed"}""", "application/json")
        val result = runBlocking {
            DashboardApi(app).exportUsage("csv", "7d") { }
        }
        assertTrue(
            "a 500 must answer Refused with the gateway's reason, not $result",
            result is ApiClient.Result.Refused &&
                result.message == "usage export failed: ledger is closed",
        )
    }
}
