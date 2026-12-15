package go.ninerouter.app

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * The path that puts a gateway log where another app can read it.
 *
 * `writeToDownloads` streams the log through `LogRedactor` before it leaves
 * the app and owns the MediaStore row's `IS_PENDING` flag, so a Downloads
 * listing never shows a half-written log and a failed export leaves no
 * invisible zero-byte entry for the next attempt to trip on. The redactor
 * itself is heavily tested; what is pinned here is the streaming wrapper —
 * that the bytes handed to the media store are the redacted ones, that the
 * row comes out of the pending state, and that a stream which fails mid-copy
 * takes the row with it.
 *
 * The media store is Robolectric's ShadowContentResolver: `insert` numbers
 * rows from a counter, so the row this export creates is the uri the shadow
 * will hand the code under test — registered before the call, because the
 * only thing between the insert and the write is the code under test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LogExportDownloadsTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private lateinit var resolver: org.robolectric.shadows.ShadowContentResolver

    /** What the export wrote, captured off the registered stream. */
    private val captured = ByteArrayOutputStream()

    /** The log as the gateway wrote it: keys the operator must not publish. */
    private val logLines = listOf(
        "GET /v1/chat?api_key=sk-1234567890abcdefghij completed",
        "Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9",
        "GET /v1/models on 127.0.0.1:20130",
        "plain line without a credential",
    )

    private lateinit var source: File

    /** The row this export's insert will create, per the shadow's counter. */
    private lateinit var rowUri: Uri

    @Before
    fun setUp() {
        resolver = Shadows.shadowOf(context.contentResolver)
        source = File(context.cacheDir, "gateway-export-source.log").apply {
            writeText(logLines.joinToString("\n") + "\n")
        }
        resolver.setNextDatabaseIdForInserts(50)
        rowUri = Uri.parse("${MediaStore.Downloads.EXTERNAL_CONTENT_URI}/51")
        resolver.registerOutputStream(rowUri, captured)
    }

    @After
    fun tearDown() {
        source.delete()
    }

    private fun export() = LogExport.Source(
        source,
        "9router-go-logs-gateway-20261127-081500.txt",
    )

    @Test
    fun `the download copy is redacted and clears the pending flag`() {
        val written = LogExport.writeToDownloads(context, export())

        assertEquals("9router-go-logs-gateway-20261127-081500.txt", written)
        assertEquals(
            logLines.joinToString("\n") { LogRedactor.redact(it) } + "\n",
            captured.toString(),
        )
        // Neither credential may survive into the copy another app reads.
        assertTrue(
            "the gateway key must not reach Downloads: ${captured}",
            !captured.toString().contains("sk-1234567890abcdefghij"),
        )
        assertTrue(
            "the bearer token must not reach Downloads: ${captured}",
            !captured.toString().contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"),
        )
        // The row went in invisible and must come out visible.
        val insert = resolver.insertStatements.single()
        assertEquals(1, insert.contentValues.getAsInteger(MediaStore.Downloads.IS_PENDING)?.toInt())
        val update = resolver.updateStatements.single()
        assertEquals(rowUri, update.uri)
        assertEquals(
            0,
            update.contentValues.getAsInteger(MediaStore.Downloads.IS_PENDING)?.toInt(),
        )
    }

    @Test
    fun `a stream that fails mid-copy deletes the pending row`() {
        resolver.registerOutputStream(
            rowUri,
            object : OutputStream() {
                override fun write(b: Int): Unit = throw IOException("downloads volume full")
            },
        )

        assertThrows(IOException::class.java) {
            LogExport.writeToDownloads(context, export())
        }

        assertTrue(
            "a failed export must not leave the row behind: ${resolver.deletedUris}",
            resolver.deletedUris.contains(rowUri),
        )
        assertTrue(
            "a row deleted on failure must never be marked visible",
            resolver.updateStatements.isEmpty(),
        )
    }
}