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
 * What [ApiClient.download] answers for a status that is not a 2xx.
 *
 * `download` is the one token-attaching method that answered every non-2xx
 * with [Result.Refused], so a stale CLI token on the export route reported
 * the gateway's "Unauthorized: admin session or CLI token required" as a
 * plain refusal - a sentence the operator cannot act on, from the one call
 * that is supposed to tell them the token went stale. [ApiClient.get] and
 * [ApiClient.getArray] already map 401 to [Result.Unauthorized]; this pins
 * the third one to the same rule.
 *
 * No request leaves the device: the base URL resolves through
 * [GatewayConfig]'s preferences, pointed at a one-connection loopback
 * listener, the way [ApiClientArrayTest] and [TelegramClientTest] do it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiClientDownloadTest {

    private lateinit var app: Context
    private lateinit var server: ServerSocket
    private lateinit var executor: ExecutorService
    private var acceptLoop = true

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        // The 401 this class pins is the stale-token one, which only happens
        // over a credential the gateway actually saw: the fixture writes the
        // two files the token derives from.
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
        // Leave the production defaults behind: these preferences are shared
        // with every other test class in this JVM.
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

    /** Answers every request with [code] and [reply]; points the client at it. */
    private fun serve(code: Int, reply: String) {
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
                        ("HTTP/1.1 $code ${if (code == 200) "OK" else "Bad Request"}\r\n" +
                            "Content-Type: application/json\r\n" +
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

    private fun download(path: String): ApiClient.Result =
        runBlocking { ApiClient(app).download(path, sink = { }) }

    /**
     * The defect: the export route answered with the gateway's own 401 words
     * and the screen reported a refusal instead of "the CLI token is stale".
     */
    @Test
    fun `a 401 on the export route answers unauthorized`() {
        serve(401, """{"error":"Unauthorized: admin session or CLI token required"}""")
        val result = download("/api/data/export")
        assertTrue(
            "a 401 must answer Unauthorized, not ${result}",
            result is ApiClient.Result.Unauthorized,
        )
    }

    /**
     * The refusal branch the 401 must not displace: a stale token is its own
     * answer, but every other non-2xx still carries the gateway's reason.
     */
    @Test
    fun `a 500 on the export route still answers refused with the gateway reason`() {
        serve(500, """{"error":"no database to back up yet"}""")
        val result = download("/api/data/export")
        assertTrue(
            "a 500 must stay a refusal, not ${result}",
            result is ApiClient.Result.Refused && result.message == "no database to back up yet",
        )
    }
}