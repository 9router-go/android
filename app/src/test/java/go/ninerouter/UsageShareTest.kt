package go.ninerouter.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * What the usage ledger's share entry point hands the operator (issue #695).
 *
 * #693 landed the wire half — [DashboardApi.exportUsage] streams the
 * gateway's own CSV or JSON — and deferred the UI half this pins: an
 * affordance beside the usage card that exports the ledger into the share
 * cache and attaches it to an ACTION_SEND intent. The FileProvider grant is
 * pinned by scanning res/xml/file_paths.xml rather than by calling
 * getUriForFile here: FileProvider resolves its roots once per process while
 * Robolectric re-roots cacheDir per test method, so a second caller in this
 * JVM would resolve against a stale root (the constraint LogExportSharesTest
 * documents by keeping one method).
 *
 * No request leaves the device: the base URL resolves through
 * [GatewayConfig]'s preferences, pointed at a one-connection loopback
 * listener, the way [UsageExportTest] does it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UsageShareTest {

    private lateinit var app: Context
    private lateinit var server: ServerSocket
    private lateinit var executor: ExecutorService
    private var acceptLoop = true

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        acceptLoop = false
        if (::server.isInitialized) server.close()
        if (::executor.isInitialized) executor.shutdownNow()
        // Leave the production defaults behind: these preferences are shared
        // with every other test class in this JVM.
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    /** Answers every request with [code] and [reply]; points the client at it. */
    private fun serve(code: Int, reply: String, contentType: String = "text/csv") {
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
                    val bytes = reply.toByteArray()
                    out.write(
                        ("HTTP/1.1 $code ${if (code == 200) "OK" else "Internal Server Error"}\r\n" +
                            "Content-Type: $contentType\r\n" +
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

    /** The export streams the gateway's ledger into the share cache, bytes intact. */
    @Test
    fun `the export streams the ledger into the share cache`() {
        val csv = "timestamp,model,prompt_tokens\n2026-12-17T10:00:00Z,gpt-5,120\n"
        serve(200, csv)
        val file = runBlocking { UsageShare.exportToCache(app, "csv", "24h") }
        assertNotNull("a 200 export must produce a share file", file)
        assertEquals(csv, file!!.readText())
        assertEquals(
            "the export must land in the directory the FileProvider grant names",
            "usage-export",
            file.parentFile?.name,
        )
    }

    /** A refused export hands out nothing — no file, no share. */
    @Test
    fun `a refused export shares nothing`() {
        serve(500, """{"error":"usage export failed: ledger is closed"}""", "application/json")
        val file = runBlocking { UsageShare.exportToCache(app, "csv", "24h") }
        assertNull("a 500 must not produce a share file", file)
    }

    /** The share sheet announces the format the operator exported. */
    @Test
    fun `the mime type follows the chosen format`() {
        assertEquals("text/csv", UsageShare.mimeFor("csv"))
        assertEquals("application/json", UsageShare.mimeFor("json"))
        assertEquals("application/octet-stream", UsageShare.mimeFor("tsv"))
    }

    /** The intent carries the file uri, not a path, and the read grant. */
    @Test
    fun `the share intent carries the file uri and the read grant`() {
        val uri = Uri.parse(
            "content://go.ninerouter.app.fileprovider/usage-export/9router-go-usage-24h.csv",
        )
        val intent = UsageShare.sendIntent(uri, "csv")
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/csv", intent.type)
        assertEquals(
            uri,
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java),
        )
        assertTrue(
            "the receiving app needs the read grant or the share opens empty",
            intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0,
        )
    }

    /** The affordance is visible on the usage card and answers a tap. */
    @Test
    fun `the usage card carries a clickable share affordance`() {
        val view = android.view.LayoutInflater.from(themedContext())
            .inflate(R.layout.fragment_home, null)
        val share = view.findViewById<View>(R.id.usage_share)
        assertNotNull("the usage card must carry the share affordance", share)
        assertTrue("the affordance must answer a tap", share.isClickable)
        val card = view.findViewById<View>(R.id.usage_card)
        var node: View? = share
        var onCard = false
        while (node != null) {
            if (node === card) {
                onCard = true
                break
            }
            node = node.parent as? View
        }
        assertTrue("the affordance must sit on the usage card", onCard)
    }

    /**
     * The grant must name the directory the export writes into: without this
     * entry getUriForFile throws at runtime for every share, and no test
     * above can see it (FileProvider's roots resolve once per process).
     */
    @Test
    fun `the FileProvider grant covers the usage share directory`() {
        val paths = File(moduleDir(), "src/main/res/xml/file_paths.xml").readText()
        assertTrue(
            "file_paths.xml must grant the usage-export cache directory: $paths",
            paths.contains("name=\"usage-export\"") &&
                paths.contains("path=\"usage-export/\""),
        )
    }

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /** The module directory, found by walking up to a layout dir. */
    private fun moduleDir(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/res/layout").isDirectory) {
            dir = dir.parentFile
        }
        return dir
            ?: error("cannot find the module res tree from ${File("").absolutePath}")
    }
}