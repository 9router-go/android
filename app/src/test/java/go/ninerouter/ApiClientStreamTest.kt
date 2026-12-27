package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What [ApiClient.stream] yields from a route that pushes instead of answering.
 *
 * Every other ApiClient read ends in `body.string()`: one buffered answer. The
 * gateway's SSE routes (`/api/translator/console-logs/stream`) never finish, so
 * buffering them would hold the whole tail in the heap and show the operator
 * nothing until the gateway closed the connection. The stream reader must hand
 * the lines over as they arrive, on the same auth plumbing the buffered reads
 * use.
 *
 * The fixture is the [ApiClientDownloadTest] one-connection loopback listener,
 * writing two SSE events and closing. No request leaves the device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiClientStreamTest {

    private lateinit var app: Context
    private lateinit var server: ServerSocket
    private lateinit var executor: ExecutorService
    private var acceptLoop = true

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        writeTokenFiles()
    }

    @After
    fun tearDown() {
        acceptLoop = false
        if (::server.isInitialized) server.close()
        if (::executor.isInitialized) executor.shutdownNow()
        val dir = GatewayLaunch.dataDir(app)
        File(dir, "machine-id").delete()
        File(dir, "auth").deleteRecursively()
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    /** Writes the pair the gateway writes, the way [GatewayService] does. */
    private fun writeTokenFiles() {
        val dir = GatewayLaunch.dataDir(app)
        File(dir, "machine-id").writeText("0123456789abcdef0123456789abcdef")
        File(dir, "auth").mkdirs()
        File(dir, "auth/cli-secret").writeText("a1b2c3d4e5f60718293a4b5c6d7e8f90".repeat(2))
    }

    /**
     * Answers every request with [code], writes [body] as the response, and
     * points the client at it. No Content-Length: the body ends at the close,
     * the shape a pushed feed has.
     */
    private fun serve(code: Int, body: String) {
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
                    sock.getInputStream().bufferedReader().let { reader ->
                        while (true) if (reader.readLine().isNullOrEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    out.write(
                        ("HTTP/1.1 $code ${if (code == 200) "OK" else "Bad Request"}\r\n" +
                            "Content-Type: text/event-stream\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(),
                    )
                    out.write(body.toByteArray())
                    out.flush()
                }
            }
        }
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
    }

    @Test
    fun `the stream reader yields the lines the gateway pushed`() {
        serve(200, "data: first line\n\ndata: second line\n\n")
        val lines = mutableListOf<String>()
        val result = runBlocking {
            DashboardApi(app).consoleLogStream({ line -> lines.add(line) })
        }
        assertTrue("the stream must answer Ok, got $result", result is ApiClient.Result.Ok)
        assertTrue(
            "the first pushed line never arrived; got $lines",
            lines.contains("data: first line"),
        )
        assertTrue(
            "the second pushed line never arrived; got $lines",
            lines.contains("data: second line"),
        )
    }

    @Test
    fun `a 401 on the stream route answers unauthorized`() {
        serve(401, """{"error":"Unauthorized: admin session or CLI token required"}""")
        val result = runBlocking {
            DashboardApi(app).consoleLogStream({ })
        }
        assertTrue(
            "a 401 over a presented token must answer Unauthorized, not ${result}",
            result is ApiClient.Result.Unauthorized,
        )
    }
}