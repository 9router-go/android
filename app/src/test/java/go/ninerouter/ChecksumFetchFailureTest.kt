package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A failed checksum fetch names its failure, not a release-pipeline defect.
 *
 * `fetchChecksums` returned null for every failure, so both refusals - the
 * install's "release carries no checksum; refusing to install" and the stage's
 * "release <v> publishes no checksum; refusing to stage" - read as a release
 * that simply publishes no digest, even when the digest file was one network
 * failure away. A 404 still means not published; anything else now travels
 * with its reason, through the [InAppUpdater.checksumsBaseUrl] seam this
 * drives instead of GitHub.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChecksumFetchFailureTest {

    private lateinit var updater: InAppUpdater
    private lateinit var worker: ExecutorService
    private var server: ServerSocket? = null
    private var serving = false

    @Before
    fun startServer() {
        updater = InAppUpdater(ApplicationProvider.getApplicationContext())
        worker = Executors.newSingleThreadExecutor()
    }

    @After
    fun stopServer() {
        serving = false
        server?.close()
        worker.shutdownNow()
    }

    /** Answers every request for `SHA256SUMS.txt` with [code] and no body. */
    private fun serve(code: Int) {
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server = listener
        serving = true
        worker.execute {
            while (serving) {
                val conn = try {
                    listener.accept()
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
                    val response = "HTTP/1.1 $code X" + crlf +
                        "Content-Length: 0" + crlf +
                        "Connection: close" + crlf + crlf
                    sock.getOutputStream().write(response.toByteArray())
                }
            }
        }
        updater.checksumsBaseUrl = "http://127.0.0.1:${listener.localPort}"
    }

    private fun stageRefusal(): String {
        val result = runBlocking {
            updater.downloadAndStageBinary(
                UpdateCheck.BinaryOnly(
                    version = "v9.9.9",
                    downloadUrl = "http://127.0.0.1:1/9router-go-android-arm64",
                    sizeBytes = 3,
                ),
            )
        }
        assertTrue("the refusal was not a failure: $result", result.isFailure)
        return result.exceptionOrNull()!!.message!!
    }

    @Test
    fun `a failing checksum fetch names the failure, not a missing checksum`() {
        serve(500)
        val message = stageRefusal()
        assertTrue(
            "the refusal blamed the release for a fetch failure: $message",
            message.contains("500"),
        )
        assertFalse(
            "a fetch failure still reads as a release-pipeline defect: $message",
            message.contains("publishes no checksum"),
        )
    }

    @Test
    fun `a 404 still reads as a release that publishes no checksum`() {
        serve(404)
        val message = stageRefusal()
        assertTrue(
            "a real 404 no longer reads as an absent checksum file: $message",
            message.contains("publishes no checksum"),
        )
    }
}