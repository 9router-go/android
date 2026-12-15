package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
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
 * The runtime log-level switch's wire contract.
 *
 * The gateway parses the level out of a body key and answers 400 for a route
 * or a shape it does not know, so a rename of either makes the Settings
 * switch silently lie about the running level: the app believes it set debug,
 * the gateway kept answering 400, and no log line changes. A body the test
 * builds itself cannot notice a rename — the assertion below drives the real
 * [DashboardApi] at a loopback listener and reads the request the app
 * actually sent, so the route and the key are pinned where they are decided.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConsoleLogLevelRouteTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private lateinit var server: ServerSocket
    private lateinit var executor: java.util.concurrent.ExecutorService
    private var acceptLoop = true

    /** Every request line the listener received, in order. */
    private val requestLines = mutableListOf<String>()

    /** The last request body the listener received. */
    private var body: String = ""

    @Before
    fun setUp() {
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
        requestLines.clear()
        GatewayConfig(context).apply {
            host = "127.0.0.1"
            port = server.localPort.toString()
        }
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    body = readRequest(sock, requestLines)
                    val reply = "{}"
                    val bytes = reply.toByteArray()
                    sock.getOutputStream().apply {
                        write(
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(),
                        )
                        write(bytes)
                        flush()
                    }
                }
            }
        }
    }

    @After
    fun tearDown() {
        acceptLoop = false
        server.close()
        executor.shutdownNow()
        GatewayConfig(context).reset(context)
    }

    /** Reads one request and appends its request line to [out]. */
    private fun readRequest(conn: Socket, out: MutableList<String>): String {
        val reader = BufferedReader(InputStreamReader(conn.getInputStream()))
        val line = reader.readLine() ?: ""
        var contentLength = 0
        while (true) {
            val header = reader.readLine() ?: break
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        val chars = CharArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = reader.read(chars, read, contentLength - read)
            if (n < 0) break
            read += n
        }
        out += line
        return String(chars, 0, read)
    }

    @Test
    fun `the level is put on the route the gateway serves, under its body key`() = runBlocking {
        val accepted = DashboardApi(context).setConsoleLogLevel("debug")

        assertTrue("the gateway must answer 2xx for the call the app makes", accepted)
        assertEquals(
            listOf("PUT /api/translator/console-logs/level HTTP/1.1"),
            requestLines,
        )
        assertEquals("""{"level":"debug"}""", body)
    }
}