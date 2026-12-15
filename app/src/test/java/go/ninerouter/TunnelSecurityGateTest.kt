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
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The pre-enable safety-gate write.
 *
 * The gateway refuses to expose itself over a tunnel unless `requireApiKey` is
 * on, and a fresh install ships with that switch off — so the first enable of
 * a lifetime is always the one that gets refused. `ensureSecurityGate` turns
 * the switch on first, as a patch of one field: a write of the whole settings
 * object could lower a live gate, and a write that runs *after* the enable
 * leaves the very refusal it exists to prevent. Neither failure is observable
 * from the app's own state, so the wire is what gets pinned here: exactly one
 * PUT, carrying only `requireApiKey: true`, before the enable, and none at all
 * when the gateway already reports the gate on.
 *
 * A loopback listener rather than a fake `ApiClient` on purpose: the order
 * the requests arrive in is the property under test, and a fake cannot record
 * it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TunnelSecurityGateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private lateinit var server: ServerSocket
    private lateinit var executor: java.util.concurrent.ExecutorService
    private var acceptLoop = true

    /** What `/api/settings` answers about the gate; flipped per test. */
    private var requireApiKeyOnGateway = false

    /** Every `METHOD path` the listener received, in order. */
    private val requests = mutableListOf<String>()

    /** Every request body the listener received, in order. */
    private val bodies = mutableListOf<String>()

    @Before
    fun setUp() {
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
        requests.clear()
        bodies.clear()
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
                    val request = readRequest(sock, requests, bodies)
                    val reply = when {
                        request.startsWith("PUT /api/settings") -> "{}"
                        request.startsWith("GET /api/settings") ->
                            """{"requireApiKey":$requireApiKeyOnGateway,"requireLogin":true}"""
                        else -> """{"success":true,"message":"started"}"""
                    }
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

    /** Reads one request, records it, and returns its request line. */
    private fun readRequest(
        conn: Socket,
        seen: MutableList<String>,
        seenBodies: MutableList<String>,
    ): String {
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
        seen += line.removeSuffix(" HTTP/1.1")
        seenBodies += String(chars, 0, read)
        return line
    }

    @Test
    fun `an off gate is lifted with one field before the enable`() = runBlocking {
        requireApiKeyOnGateway = false

        val result = TunnelApiClient(context).enable()

        assertEquals(
            "the gate write must precede the enable, never follow it",
            listOf("GET /api/settings", "PUT /api/settings", "POST /api/tunnel/enable"),
            requests,
        )
        val puts = requests.indices.filter { requests[it].startsWith("PUT") }
        assertEquals(
            "the gate is one write of one field, never a settings rewrite",
            1,
            puts.size,
        )
        val putBody = JSONObject(bodies[puts.single()])
        assertEquals(
            "the patch carries only the field it reads",
            listOf("requireApiKey"),
            putBody.keys().asSequence().toList(),
        )
        assertTrue("the patch lifts the gate", putBody.getBoolean("requireApiKey"))
        assertTrue(
            "the enable itself must still run: $result",
            result is TunnelApiClient.Result.Ok,
        )
    }

    @Test
    fun `an on gate is left alone`() = runBlocking {
        requireApiKeyOnGateway = true

        val result = TunnelApiClient(context).enable()

        assertEquals(
            listOf("GET /api/settings", "POST /api/tunnel/enable"),
            requests,
        )
        assertTrue(
            "a live gate must not be written over",
            requests.none { it.startsWith("PUT") },
        )
        assertTrue(
            "the enable itself must still run: $result",
            result is TunnelApiClient.Result.Ok,
        )
    }
}