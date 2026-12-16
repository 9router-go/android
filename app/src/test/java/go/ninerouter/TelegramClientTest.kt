package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * What the buyer actually receives, and what a broken send reports.
 *
 * These pin the wire contract of a sale: the chat the message lands in, the
 * caption and the document, and the fact that a rejected send is reported
 * rather than swallowed. A sale whose backup never arrived looks identical to
 * a successful one until the buyer opens it — by then the operator has moved
 * on — so the distinguishing information is asserted here rather than left to
 * the operator's eye.
 *
 * No request leaves the device: [TelegramClient.baseUrl] is pointed at a
 * one-connection HTTP listener on loopback for the duration of each test and
 * restored after, so a credential the operator entered in Settings is never
 * used to send a real message by the suite.
 *
 * A raw [ServerSocket] rather than a test HTTP library on purpose: the module
 * has no mock-web-server dependency and none is available offline, so the
 * listener is the smallest thing that can read one request and answer it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelegramClientTest {

    private lateinit var server: ServerSocket
    private lateinit var prefs: TelegramPrefs
    private lateinit var app: android.content.Context

    /** The last request the listener received: request line and body. */
    private var requestLine: String? = null
    private var body: String = ""
    private var acceptLoop = true
    private lateinit var executor: ExecutorService

    /**
     * How long the slow-answer listener holds Telegram's reply: past OkHttp's
     * 10-second default read timeout, so the send under test can only pass by
     * outliving that budget.
     */
    private val pastDefaultReadTimeoutMs = 11_000L

    /**
     * Answers every request with [reply] and status [code].
     *
     * [delayMs] holds the answer, [dropFirstConnection] closes the first
     * accepted connection without one — the way a phone moving between cells
     * leaves a request in flight; the connection after it is answered.
     */
    private fun serve(code: Int, reply: String, delayMs: Long = 0, dropFirstConnection: Boolean = false) {
        // No-op the first time; safe afterwards. A second listener is only
        // needed by the refusal test, which must not reuse the accept thread
        // the previous server already closed.
        if (::executor.isInitialized) executor.shutdownNow()
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
        executor.execute {
            var dropNext = dropFirstConnection
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                if (dropNext) {
                    // The request was read and sent; the answer never is.
                    dropNext = false
                    readRequest(conn)
                    conn.close()
                    continue
                }
                conn.use { sock ->
                    try {
                        readRequest(sock)
                        // Hold the answer before responding: the slow-answer
                        // test needs the reply to land after OkHttp's default
                        // read budget has already expired.
                        if (delayMs > 0) Thread.sleep(delayMs)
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
                    } catch (_: Exception) {
                        // The client hung up first — its own timeout fired —
                        // so there is no socket left to answer on.
                    }
                }
            }
        }
        TelegramClient.baseUrl = "http://127.0.0.1:${server.localPort}/bot"
    }

    /** Reads the request line and body of one already-accepted connection. */
    private fun readRequest(conn: Socket) {
        val reader = BufferedReader(InputStreamReader(conn.getInputStream()))
        requestLine = reader.readLine()
        var contentLength = 0
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        val chars = CharArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = reader.read(chars, read, contentLength - read)
            if (n < 0) break
            read += n
        }
        body = String(chars, 0, read)
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        serve(code = 200, reply = """{"ok":true,"result":{"message_id":7}}""")
        prefs = TelegramPrefs(app).apply {
            token = "test-token"
            chatId = "12345"
        }
    }

    // One teardown only. Restoring the endpoint here means the test URL cannot
    // leak into the next test class in the same JVM, and the assertion pins
    // that the production URL is what the suite leaves behind.
    @After
    fun tearDown() {
        acceptLoop = false
        server.close()
        executor.shutdownNow()
        TelegramClient.baseUrl = "https://api.telegram.org/bot"
        assertEquals(
            "the suite must leave the real endpoint in place",
            "https://api.telegram.org/bot",
            TelegramClient.baseUrl,
        )
    }

    /** A zip on disk: the backup a sale hands over. */
    private fun backupFile(): File {
        val dir = File(app.cacheDir, "telegram-test").apply { mkdirs() }
        return File(dir, "instance-1.zip").apply {
            writeBytes("PK\u0003\u0004fake-archive-bytes".toByteArray())
        }
    }

    /**
     * The caption carries the instance, the port and the size — the facts the
     * buyer needs before they spend bandwidth on the download.
     */
    @Test
    fun `sendDocument posts the caption, chat id and document`() = runBlocking {
        val client = TelegramClient(prefs)
        val result = client.sendDocument(backupFile(), "Backup of instance 1 on :20131 (3 KB)")

        assertTrue("send must report success", result is TelegramClient.Result.Sent)

        assertTrue("method and path must be a POST to sendDocument", requestLine?.contains("POST /bottest-token/sendDocument") == true)
        assertTrue("the chat the buyer receives in is the configured one", body.contains("name=\"chat_id\""))
        assertTrue("the chat id is the operator's, not a default", body.contains("12345"))
        assertTrue("the caption is what the buyer reads first", body.contains("Backup of instance 1 on :20131"))
        assertTrue("the document must actually be attached", body.contains("filename=\"instance-1.zip\""))
    }

    /**
     * A credential is only ever in the create response — the gateway returns it
     * once and stores a hash. If the send is what carries it, the send body is
     * where that one chance lives.
     */
    @Test
    fun `sendMessage sends the text and parse mode`() = runBlocking {
        val client = TelegramClient(prefs)
        val key = "sk-9r-abcdef123456"
        val text = "Gateway 1\nhttps://tunnel.example/\n$key"
        val result = client.sendMessage(text)

        assertTrue("send must report success", result is TelegramClient.Result.Sent)

        assertTrue("the send is a POST to sendMessage", requestLine?.contains("POST /bottest-token/sendMessage") == true)
        assertTrue("the credential must reach the buyer", body.contains(key))
        assertTrue("the chat is the operator's", body.contains("12345"))
        assertTrue("the message keeps its HTML formatting", body.contains("parse_mode"))
    }

    /**
     * `parse_mode` is HTML, so every `<`, `>` and `&` the message carries has
     * to arrive escaped: Telegram answers 400 "can't parse entities" on a raw
     * one, which is a rejected send for a message that was correct in every
     * other respect. The sale URL's query string is where the raw `&` always
     * lives, and a pasted key may carry angle brackets.
     *
     * The expectations are built rather than spelled out, so the escaped
     * spelling the wire must carry is stated exactly once.
     */
    @Test
    fun `an html message keeps its entities escaped`() = runBlocking {
        val ampersand = "&" + "amp;"
        val lessThan = "&" + "lt;"
        val greaterThan = "&" + "gt;"
        val text = "Gateway 1\nhttps://tunnel.example/?instance=7&port=20131\n<key> sk-legacy"

        val result = TelegramClient(prefs).sendMessage(text)

        assertTrue("send must report success", result is TelegramClient.Result.Sent)
        assertTrue("the message still asks for HTML", body.contains("\"parse_mode\":\"HTML\""))
        assertEquals(
            "every entity the parser requires must travel escaped",
            text.replace("&", ampersand).replace("<", lessThan).replace(">", greaterThan),
            JSONObject(body).getString("text"),
        )
        assertTrue("no raw ampersand may reach the parser", !body.contains("&port=20131"))
        assertTrue("no raw opening tag may reach the parser", !body.contains("<key>"))
    }

    /**
     * A refused send is a Settings problem (bad token, wrong chat), and it must
     * not be reported as success: the operator is told which half failed at
     * the moment it matters.
     */
    @Test
    fun `a refused send is reported, not swallowed as success`() = runBlocking {
        // Telegram refuses with 400 and a body that names the problem.
        serve(code = 400, reply = """{"ok":false,"description":"Bad Request: chat not found"}""")

        val result = TelegramClient(prefs).sendMessage("Gateway 1\nkey")

        assertTrue("a refused send must be reported", result is TelegramClient.Result.Rejected)
        result as TelegramClient.Result.Rejected
        assertTrue("the reason is the one Telegram gave", result.reason.contains("chat not found"))
    }

    /** A dead network is a different failure from a refused send. */
    @Test
    fun `an unreachable Telegram is a failure, not a rejection`() = runBlocking {
        TelegramClient.baseUrl = "http://127.0.0.1:1/"

        val result = TelegramClient(prefs).sendMessage("Gateway 1\nkey")

        assertTrue("an unreachable endpoint must fail the send", result is TelegramClient.Result.Failed)
    }

    /**
     * A document upload finishes at Telegram's pace, not at OkHttp's default
     * 10-second read budget. A backup a sale hands over is a large body to
     * write and the answer can be slow — the default read budget abandons a
     * call whose response has not landed in 10 seconds and the send is
     * reported as a plain failure over a message Telegram may still deliver.
     * [TelegramClient]'s own budgets are sized for the upload, so a slow
     * answer completes instead.
     */
    @Test
    fun `a slow document upload is not abandoned at the default read timeout`() = runBlocking {
        // The listener drains the whole upload, then holds the answer past
        // OkHttp's default 10s read budget before responding at all.
        serve(
            code = 200,
            reply = """{"ok":true,"result":{"message_id":7}}""",
            delayMs = pastDefaultReadTimeoutMs,
        )

        val result = TelegramClient(prefs).sendDocument(
            backupFile(),
            "Backup of instance 1 on :20131 (3 KB)",
        )

        assertTrue(
            "a slow answer must not abandon the send — the default read budget would report Failed here",
            result is TelegramClient.Result.Sent,
        )
    }

    /**
     * The Bot API answers with JSON. What sits in front of it does not: a
     * CDN, a captive portal or an overloaded edge node answers a send with an
     * HTML error page or with nothing at all. Parsing either as the object the
     * call promises is a `JSONException`, which is a `RuntimeException` — the
     * `catch (e: IOException)` around the call does not see it, so it escaped
     * the coroutine and took the screen down with it, over a send that simply
     * had not happened. It is a [Result.Rejected] carrying what the server
     * actually answered, which is the outcome the caller already renders.
     */
    @Test
    fun `a non-JSON error page is a rejection, not a crash`() = runBlocking {
        serve(code = 502, reply = """<html><body>502 Bad Gateway</body></html>""")

        val result = TelegramClient(prefs).sendMessage("Gateway 1\nkey")

        assertTrue(
            "an HTML error page must be a rejection the caller can render",
            result is TelegramClient.Result.Rejected,
        )
        result as TelegramClient.Result.Rejected
        assertTrue(
            "the reason must be what the server answered",
            result.reason.contains("502 Bad Gateway"),
        )
    }

    /** The same guard over an answer with no body at all. */
    @Test
    fun `an empty answer is a rejection, not a crash`() = runBlocking {
        serve(code = 503, reply = "")

        val result = TelegramClient(prefs).sendDocument(
            backupFile(),
            "Backup of instance 1 on :20131 (3 KB)",
        )

        assertTrue(
            "an empty answer must be a rejection the caller can render",
            result is TelegramClient.Result.Rejected,
        )
    }

    /**
     * The Bot API refuses a document over 50 MB, and it enforces that ceiling
     * server-side, after the whole body has been sent: an over-ceiling backup
     * costs a full upload over the phone's connection and is then rejected
     * anyway. The check belongs on this side, so a document Telegram will not
     * take is answered as a rejection before a byte leaves the device.
     */
    @Test
    fun `a document the Bot API will not take never reaches the wire`() = runBlocking {
        requestLine = null
        body = ""

        val file = File(File(app.cacheDir, "telegram-test").apply { mkdirs() }, "huge-instance.zip")
        // Sparse: length is the only fact the guard reads, so the file is 51 MB
        // of holes rather than 51 MB of bytes.
        RandomAccessFile(file, "rw").use { it.setLength(51L * 1024 * 1024) }

        val result = TelegramClient(prefs).sendDocument(
            file,
            "Backup of instance 7 on :20131 (51 MB)",
        )

        assertTrue(
            "an over-ceiling document must be a rejection",
            result is TelegramClient.Result.Rejected,
        )
        result as TelegramClient.Result.Rejected
        assertTrue("the reason must name the ceiling", result.reason.contains("50 MB"))
        assertEquals("no request may reach the wire", null, requestLine)
    }

    /**
     * Nothing configured means nothing sent and nothing changed — the operator
     * has not entered a bot token yet, so no request belongs on the wire.
     */
    @Test
    fun `no credential means no request is made`() = runBlocking {
        requestLine = null
        body = ""
        prefs.token = ""
        prefs.chatId = ""

        val result = TelegramClient(prefs).sendMessage("Gateway 1\nkey")

        assertTrue("unconfigured is its own outcome", result is TelegramClient.Result.NotConfigured)
        assertEquals("no request must reach the wire", null, requestLine)
    }

    /**
     * A phone mid-sale drops its connection for a moment. `getMe` is an
     * idempotent read with nothing sent behind it, so one dropped connection
     * must not leave the Settings row reporting a live bot token as broken —
     * the check is retried once, and the answer of that retry is the one the
     * row reports.
     */
    @Test
    fun `a dropped connection on the token check is retried once`() = runBlocking {
        // The first connection is accepted and closed without an answer; the
        // retry lands on a connection that is answered.
        serve(code = 200, reply = """{"ok":true,"result":{"message_id":7}}""", dropFirstConnection = true)

        val result = TelegramClient(prefs).verify()

        assertTrue(
            "a dropped token check must be retried, not reported as broken",
            result is TelegramClient.Result.Sent,
        )
        assertTrue(
            "the retry must reach getMe for the real token",
            requestLine?.contains("GET /bottest-token/getMe") == true,
        )
    }
}