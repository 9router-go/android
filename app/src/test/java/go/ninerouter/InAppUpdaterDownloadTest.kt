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

    /** The bytes the listener serves; this test knows their digest. */
    private val payload = "fixed-gateway-apk-bytes-0123456789"

    /** The name `download` writes under, in this app's cache. */
    private val cacheFile: File get() = File(context.cacheDir, "gateway-update.bin")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
        requestLines.clear()
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    requestLines += readRequestLine(sock)
                    val bytes = payload.toByteArray()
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
        cacheFile.delete()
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
        assertFalse(
            "the mismatched bytes must not stay in the cache for a later install",
            cacheFile.exists(),
        )
    }

    @Test
    fun `the matching digest lets the verified bytes through`() {
        val result = runBlocking {
            InAppUpdater(context).downloadAndInstall(
                "http://127.0.0.1:$port/9router-go.apk",
                sha256Hex(payload),
            )
        }

        assertTrue(
            "the verified bytes must reach the installer's step",
            cacheFile.exists() && cacheFile.readBytes().contentEquals(payload.toByteArray()),
        )
        assertTrue(
            "a verified download must not be reported as a digest failure: " +
                "${result.exceptionOrNull()?.message}",
            result.isSuccess,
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
        assertFalse(cacheFile.exists())
    }
}