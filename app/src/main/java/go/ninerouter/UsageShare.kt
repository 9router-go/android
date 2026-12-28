package go.ninerouter.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

/**
 * Exports the usage ledger and hands it to another app (issue #695).
 *
 * #693 landed the wire half — [DashboardApi.exportUsage] streams the
 * gateway's own CSV or JSON — and deferred this UI half: the usage card
 * could read aggregates, but the ledger itself could only leave the phone
 * through the web dashboard. This writes the export into the share cache
 * and builds the send intent; the cache copy exists because a share hands
 * the receiver a Uri it opens later, after this process may have moved on.
 *
 * The file name is fixed per period and format, so a repeated export
 * overwrites its own previous copy instead of accumulating ones — the
 * share cache keeps exactly one ledger per shape the operator can ask for.
 */
object UsageShare {

    /** Directory under the app's cache that FileProvider is scoped to. */
    private const val SHARE_DIR = "usage-export"

    /**
     * Streams the gateway's ledger into the share cache.
     *
     * Null when the export was refused or the gateway unreachable — the
     * caller toasts and shares nothing, because a half-written ledger or an
     * error body presented as the export is worse than no file at all. The
     * sink only runs on a 200 ([ApiClient.download] answers the rest before
     * it opens a stream), so a refusal leaves no file behind.
     */
    suspend fun exportToCache(context: Context, format: String, period: String): File? {
        val dir = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }
        val ext = if (format.equals("json", ignoreCase = true)) "json" else "csv"
        val target = File(dir, "9router-go-usage-$period.$ext")
        val result = DashboardApi(context).exportUsage(format, period) { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        return if (result is ApiClient.Result.Ok) target else null
    }

    /** The content:// Uri the share sheet is handed, through the grant. */
    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )

    /**
     * The send intent carrying [uri].
     *
     * ACTION_SEND with EXTRA_STREAM, not EXTRA_TEXT: the ledger is a file,
     * and a receiving app that gets text collapses it into a chat message
     * that nobody can reopen in a spreadsheet. The read grant is what lets
     * the receiver open the Uri at all — without it the share opens empty.
     */
    fun sendIntent(uri: Uri, format: String): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = mimeFor(format)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    /** The mime the share sheet announces for [format]. */
    fun mimeFor(format: String): String = when (format.lowercase()) {
        "csv" -> "text/csv"
        "json" -> "application/json"
        else -> "application/octet-stream"
    }
}