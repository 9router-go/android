package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The one digest check between GitHub and an installed APK.
 *
 * `download` sha256s every byte it writes and deletes the cache file on a
 * mismatch before rethrowing, and that branch was untested: a mismatch that
 * silently returned would install substituted bytes with the operator's
 * consent already given, and a cache file left behind would be indistinguishable
 * next time.
 *
 * A loopback listener serves fixed bytes the way [ApiClientObjectTest] does —
 * the module has no mock-web-server dependency, and none is available offline.
 * The cache file and the listener are named in every case so both outcomes are
 * observed, not just the exception.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InAppUpdaterDownloadTest {

    private lateinit var updater: InAppUpdater
    private lateinit var worker: ExecutorService
    private lateinit var server: ServerSocket
    private lateinit var cacheFile: File
    private var serving = false

    @Before
    fun startServer() {
        updater = InAppUpdater(ApplicationProvider.getApplicationContext())
        worker = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        serving = true
        worker.execute {
            while (serving) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    sock.getInputStream().bufferedReader().let { reader ->
                        while (true) if (reader.readLine().isNullOrEmpty()) break
                    }
                    // CRLF from char codes: the response must carry the real
                    // carriage returns, not escape text.
                    val crlf = charArrayOf(13.toChar(), 10.toChar()).concatToString()
                    val response = "HTTP/1.1 200 X" + crlf +
                        "Content-Type: application/octet-stream" + crlf +
                        "Content-Length: ${BYTES.size}" + crlf +
                        "Connection: close" + crlf + crlf
                    val out = sock.getOutputStream()
                    out.write(response.toByteArray())
                    out.write(BYTES)
                }
            }
        }
        cacheFile = File(
            ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir,
            "gateway-update.bin",
        )
        cacheFile.delete()
    }

    @After
    fun stopServer() {
        serving = false
        server.close()
        worker.shutdownNow()
        cacheFile.delete()
    }

    @Test
    fun `the matching digest stages the served bytes`() {
        val file = updater.downloadForTest(url(), BYTES_SHA256)
        assertEquals(BYTES.size.toLong(), file.length())
        assertArrayEquals(BYTES, file.readBytes())
    }

    @Test
    fun `a wrong digest fails, deletes the cache file and names the mismatch`() {
        val wrong = "0".repeat(64)
        val error = assertThrows("a wrong digest must not stage", RuntimeException::class.java) {
            updater.downloadForTest(url(), wrong)
        }
        assertTrue(
            "the mismatch was not named: ${error.message}",
            error.message!!.startsWith("checksum mismatch: expected $wrong, got "),
        )
        // The bytes are on the cache only while they are verified: leaving them
        // invites a stale file being installed, or staged, later.
        assertFalse("the cache file survived a mismatch", cacheFile.exists())
    }

    private fun url(): String = "http://127.0.0.1:${server.localPort}/gateway-update.bin"

    private companion object {
        /** The bytes the listener serves: a few lines is enough to hash. */
        val BYTES = "9router-go gateway binary".repeat(64).toByteArray()
        val BYTES_SHA256: String =
            MessageDigest.getInstance("SHA-256").digest(BYTES)
                .joinToString("") { "%02x".format(it) }
    }
}