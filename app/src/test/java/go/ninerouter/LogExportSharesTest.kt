package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The share cache's retention rule.
 *
 * `uriFor` copies each log into `cacheDir/log-export` under its export name,
 * and a handed-out content:// grant only needs the file it names while the
 * share is live. Nothing used to remove the previous pair, so every repeated
 * share left one more copy of both logs — megabytes each — sitting in the
 * cache. What is pinned here: one export pair per share, and the pair the
 * current share is writing stays intact while its second file is still
 * being added.
 *
 * One method, because Robolectric re-roots `cacheDir` per test method while
 * `FileProvider` resolves its roots once per process: a second method calling
 * `getUriForFile` here would fail on the stale root, not on the rule.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LogExportSharesTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    /** Where `uriFor` writes, per res/xml/file_paths.xml. */
    private val shareDir: File get() = File(context.cacheDir, "log-export")

    /** Both logs staged the way `sources` hands them over. */
    private val logLines = """
        GET /v1/chat?api_key=SECRET_KEY completed
        plain line without a credential
    """.trimIndent()

    private lateinit var gatewayLog: File
    private lateinit var appLog: File

    @Before
    fun setUp() {
        gatewayLog = File(context.cacheDir, "share-gateway-${System.nanoTime()}.log")
            .apply { writeText(logLines + "\n") }
        appLog = File(context.cacheDir, "share-app-${System.nanoTime()}.log")
            .apply { writeText(logLines + "\n") }
    }

    @After
    fun tearDown() {
        shareDir.deleteRecursively()
        gatewayLog.delete()
        appLog.delete()
    }

    /** One export as `LogsFragment` builds it, sharing both logs under [stamp]. */
    private fun export(stamp: String): List<LogExport.Source> = listOf(
        LogExport.Source(gatewayLog, "9router-go-logs-gateway-$stamp.txt"),
        LogExport.Source(appLog, "9router-go-logs-app-$stamp.txt"),
    )

    private fun share(stamp: String) = export(stamp).forEach { LogExport.uriFor(context, it) }

    @Test
    fun `an export leaves only its own pair in the share cache`() {
        share("20261126-120000")
        share("20261127-120000")
        assertEquals(
            "the previous export's copies must not outlive the share: ${shareDir.list()?.sorted()}",
            listOf("9router-go-logs-app-20261127-120000.txt", "9router-go-logs-gateway-20261127-120000.txt"),
            shareDir.list()?.sorted(),
        )

        // Sharing again keeps both files of the pair being written: the
        // second call must not delete what the first call already wrote.
        val next = "20261128-120000"
        val sources = export(next)
        LogExport.uriFor(context, sources[0])
        LogExport.uriFor(context, sources[1])
        assertEquals(
            "the gateway copy must survive the app copy being written: ${shareDir.list()}",
            listOf("9router-go-logs-app-$next.txt", "9router-go-logs-gateway-$next.txt"),
            shareDir.list()?.sorted(),
        )
        val appCopy = File(shareDir, sources[1].name).readText()
        assertTrue("the shared copy must keep the plain line", appCopy.contains("plain line without a credential"))
        assertTrue("the shared copy must not keep the secret", !appCopy.contains("SECRET_KEY"))
    }
}