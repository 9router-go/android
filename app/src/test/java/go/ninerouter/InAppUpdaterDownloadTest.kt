package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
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
 * The digest check that stands between a GitHub release and an installed APK.
 *
 * `download` sha256s the bytes it wrote to the cache and deletes the cache
 * file on a mismatch — that branch is the only thing that keeps substituted
 * bytes from being installed after the operator has already consented to a
 * version number. A mismatch that returned the file anyway would look exactly
 * like a successful update until the first launch of bytes nobody published.
 *
 * The cache entry itself is per-download (`gateway-update-<nanoTime>.bin`) and
 * removed once the caller is done with it — after the install session, after
 * the stage copy — so two downloads cannot clobber one file and the cache does
 * not collect every update's bytes until the process dies.
 *
 * A loopback listener serves fixed bytes for the duration of each test. The
 * URL is the caller's argument, so the whole download-and-verify step runs
 * against it without touching GitHub, and `UpdateLogicTest` keeps the pure
 * parsing the way it was.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InAppUpdaterDownloadTest {

    private lateinit var context: android.content.Context
    private lateinit var server: ServerSocket
    private lateinit var executor: java.util.concurrent.ExecutorService
    private var acceptLoop = true

    /** Every request line the listener received, in order. */
    private val requestLines = mutableListOf<String>()

    /** The bytes the listener serves for a path no test has named. */
    private val payload = "fixed-gateway-apk-bytes-0123456789"

    /** Bytes served per exact request path; everything else gets [payload]. */
    private val payloads = mutableMapOf<String, ByteArray>()

    /** The cache entries `download` leaves, under whatever names it chose. */
    private val cacheEntries: List<File>
        get() = context.cacheDir
            ?.listFiles()
            ?.filter { it.name.startsWith("gateway-update") }
            ?: emptyList()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
        requestLines.clear()
        payloads.clear()
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    val requestLine = readRequestLine(sock)
                    requestLines += requestLine
                    val path = requestLine.substringAfter(' ').substringBefore(' ')
                    val bytes = payloads[path] ?: payload.toByteArray()
                    sock.getOutputStream().apply {
                        write(
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/octet-stream\r\n" +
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
        cacheEntries.forEach { it.delete() }
    }

    /** Reads one request, body included, and returns its request line. */
    private fun readRequestLine(conn: Socket): String {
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
        val body = CharArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = reader.read(body, read, contentLength - read)
            if (n < 0) break
            read += n
        }
        return line
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private val port: Int get() = server.localPort

    @Test
    fun `a wrong digest fails the download and leaves no cache file`() {
        val result = runBlocking {
            InAppUpdater(context).downloadAndInstall(
                "http://127.0.0.1:$port/9router-go.apk",
                "0".repeat(64),
            )
        }

        assertTrue("the download must fail, not hand the bytes on", result.isFailure)
        assertTrue(
            "the reason must name the digest: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("checksum mismatch") == true,
        )
        assertTrue(
            "the mismatched bytes must not stay in the cache for a later install: " +
                "${cacheEntries.map { it.name }}",
            cacheEntries.isEmpty(),
        )
    }

    @Test
    fun `the matching digest installs the verified bytes and empties the cache`() {
        val result = runBlocking {
            InAppUpdater(context).downloadAndInstall(
                "http://127.0.0.1:$port/9router-go.apk",
                sha256Hex(payload),
            )
        }

        assertTrue(
            "the verified bytes must reach the installer's step: " +
                "${result.exceptionOrNull()?.message}",
            result.isSuccess,
        )
        assertTrue(
            "the install must remove the cache entry it took its bytes from, " +
                "not leave them to collect: ${cacheEntries.map { it.name }}",
            cacheEntries.isEmpty(),
        )
    }

    @Test
    fun `a release that publishes no digest is refused before any download`() {
        val result = runBlocking {
            InAppUpdater(context).downloadAndInstall(
                "http://127.0.0.1:$port/9router-go.apk",
                null,
            )
        }

        assertTrue(result.isFailure)
        assertTrue(
            "the refusal must name the missing checksum: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("no checksum") == true,
        )
        assertTrue("no request may leave the device", requestLines.isEmpty())
        assertTrue(cacheEntries.isEmpty())
    }

    @Test
    fun `a second download gets its own file and the first still holds its bytes`() {
        val payloadA = "first-asset-bytes-AAAAAAAAAAAA"
        val payloadB = "second-asset-bytes-BBBBBBBBBBBB"
        payloads["/dl/a"] = payloadA.toByteArray()
        payloads["/dl/b"] = payloadB.toByteArray()
        val updater = InAppUpdater(context)

        val first = runBlocking {
            updater.download("http://127.0.0.1:$port/dl/a", sha256Hex(payloadA))
        }
        val second = runBlocking {
            updater.download("http://127.0.0.1:$port/dl/b", sha256Hex(payloadB))
        }

        assertFalse(
            "two downloads must not share one cache file: both landed at ${first.name}",
            first.absolutePath == second.absolutePath,
        )
        assertTrue(
            "the first download's file must still hold the first asset's bytes, " +
                "not whichever bytes landed last",
            first.readBytes().contentEquals(payloadA.toByteArray()),
        )
        assertTrue(
            "the second download's file must hold the second asset's bytes",
            second.readBytes().contentEquals(payloadB.toByteArray()),
        )
    }

    @Test
    fun `a staged gateway binary leaves no cache entry behind`() {
        val binaryPayload = "gateway-binary-bytes-CCCCCCCCCCCC"
        payloads["/releases/download/v9.9.8/SHA256SUMS.txt"] =
            "${sha256Hex(binaryPayload)}  9router-go-android-arm64".toByteArray()
        payloads["/9router-go-android-arm64"] = binaryPayload.toByteArray()
        val updater = InAppUpdater(context).apply {
            checksumsBaseUrl = "http://127.0.0.1:$port"
        }

        val staged = runBlocking {
            updater.downloadAndStageBinary(
                UpdateCheck.BinaryOnly(
                    version = "v9.9.8",
                    downloadUrl = "http://127.0.0.1:$port/9router-go-android-arm64",
                    sizeBytes = binaryPayload.length.toLong(),
                ),
            )
        }

        assertTrue(
            "the stage must succeed: ${staged.exceptionOrNull()?.message}",
            staged.isSuccess,
        )
        assertEquals(
            "the staged copy must hold the verified bytes",
            binaryPayload,
            staged.getOrNull()!!.readText(),
        )
        assertEquals(
            "the stage must remove the cache entry it copied from, " +
                "not leave it to collect: ${cacheEntries.map { it.name }}",
            emptyList<File>(),
            cacheEntries,
        )
    }
}
