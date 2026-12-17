package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a 401 answers when no credential was on the wire.
 *
 * [ApiClient] maps every 401 to [Result.Unauthorized], which the screens read
 * as "the CLI token is stale, the DATA_DIR moved". That is only true when a
 * token was actually presented. The gateway writes `machine-id` and
 * `auth/cli-secret` as it boots, and until it has, [CliToken] derives nothing
 * and `applyAuth` attaches no header: a gateway that is still starting answers
 * 401 to a request that carried no credential at all. Reporting that as a
 * moved data directory sends the operator to migrate a directory that never
 * moved.
 *
 * A 401 over a request that *did* carry a token is still the stale-token
 * answer, so both shapes are pinned here.
 *
 * No request leaves the device: [GatewayConfig] is pointed at a
 * one-connection loopback listener that records the request head, the way
 * [ApiClientDownloadTest] and [TelegramClientTest] do it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiClientUnauthorizedTest {

    private lateinit var app: Context
    private lateinit var server: ServerSocket
    private lateinit var executor: ExecutorService
    private var acceptLoop = true

    /** Every request line the listener saw, header case as OkHttp wrote it. */
    private val requestLines = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        // The state under test is a data directory with no credential files:
        // nothing derived, so no header attached.
        val dir = dataDir()
        File(dir, "machine-id").delete()
        File(dir, "auth").deleteRecursively()
    }

    @After
    fun tearDown() {
        acceptLoop = false
        if (::server.isInitialized) server.close()
        if (::executor.isInitialized) executor.shutdownNow()
        val dir = dataDir()
        File(dir, "machine-id").delete()
        File(dir, "auth").deleteRecursively()
        // Leave the production defaults behind: these preferences are shared
        // with every other test class in this JVM.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    /** The directory [ApiClient] derives its token from. */
    private fun dataDir(): File = GatewayLaunch.dataDir(app)

    /** Writes the two files a token derives from, the way the gateway does. */
    private fun writeTokenFiles() {
        val dir = dataDir()
        File(dir, "machine-id").writeText("0123456789abcdef0123456789abcdef")
        File(dir, "auth").mkdirs()
        File(dir, "auth/cli-secret").writeText("a1b2c3d4e5f60718293a4b5c6d7e8f90".repeat(2))
    }

    /** Answers every request with [code] and [reply]; records what it was sent. */
    private fun serve(code: Int, reply: String) {
        if (::executor.isInitialized) executor.shutdownNow()
        requestLines.clear()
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
                    // lets the write below reach the socket, and the head it
                    // read is the proof of what credential rode the wire.
                    sock.getInputStream().bufferedReader().let { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            requestLines += line
                        }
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

    private fun tokenOnWire(): Boolean =
        requestLines.any { it.startsWith("x-9r-cli-token", ignoreCase = true) }

    /**
     * The defect: a 401 to a request that carried no credential is reported as
     * a stale token, which blames a data-directory move for a gateway that has
     * not written its files yet.
     */
    @Test
    fun `a 401 with no credential on the wire is a refusal naming the gateway reason`() {
        assertTrue(
            "the fixture directory must derive no token",
            CliToken(app).token(dataDir()).isEmpty(),
        )
        serve(401, """{"error":"unauthorized"}""")

        val result = runBlocking { ApiClient(app).get("/api/keys") }

        assertTrue(
            "a 401 with no credential presented must not answer Unauthorized, got $result",
            result is ApiClient.Result.Refused,
        )
        result as ApiClient.Result.Refused
        assertEquals(401, result.code)
        assertEquals("unauthorized", result.message)
        assertFalse(
            "the request carried a CLI token header: $requestLines",
            tokenOnWire(),
        )
        assertTrue("the listener never saw the request: $requestLines", requestLines.isNotEmpty())
    }

    /**
     * The other half: a token that *was* presented and still refused is the
     * stale-token answer the screens already draw.
     */
    @Test
    fun `a 401 with a token on the wire is still the stale token`() {
        writeTokenFiles()
        assertTrue(
            "the fixture directory must derive a token",
            CliToken(app).token(dataDir()).isNotEmpty(),
        )
        serve(401, """{"error":"unauthorized"}""")

        val result = runBlocking { ApiClient(app).get("/api/keys") }

        assertTrue(
            "a 401 over a presented token must answer Unauthorized, got $result",
            result is ApiClient.Result.Unauthorized,
        )
        assertTrue("the token must ride the wire: $requestLines", tokenOnWire())
    }
}