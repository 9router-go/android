package go.ninerouter.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * One written archive, as the registry remembers it.
 *
 * [name] is the best display name available at write time — the document the
 * picker produced, which for a SAF uri is the document id rather than a pretty
 * filename — and [uri] is the handle an operator would need to find or delete
 * the file again. [bytes] is what [DataDirBackup.export] measured, and [at]
 * the moment the export succeeded, in epoch milliseconds.
 */
data class BackupRecord(
    val name: String,
    val uri: String,
    val bytes: Long,
    val at: Long,
)

/**
 * The archives this app has written, so an operator thinning a long history
 * can list and prune them from inside the app instead of by hand in a file
 * manager.
 *
 * `suggestedName` in [DataDirBackup] was the only archive bookkeeping there
 * was, and it names a file about to be written rather than recording one that
 * was. This store records each [DataDirBackup.Result.Exported] — name, uri,
 * timestamp, byte count — beside the data directories it was taken from
 * ([DataDirStore]), as one JSON array under a single key, the same shape and
 * for the same reason: the set is small, and a single blob keeps the
 * read-modify-write atomic under the lock SharedPreferences already takes.
 *
 * The write is gated on the export's success branch: [record] takes the
 * [DataDirBackup.Result] and writes nothing unless it is `Exported`, so a
 * failed export — the gateway still running, storage unavailable — leaves no
 * row describing an archive that was never written.
 *
 * Retention is keep-newest: every record drops the rows past the newest
 * [DEFAULT_KEEP], so a long history thins itself instead of growing without
 * bound. Age-based pruning was left out — the count rule is the one the
 * registry needs to stop the growth, and an age rule would delete an archive
 * the operator still considers current.
 */
class BackupRegistry(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("backup_registry", Context.MODE_PRIVATE)

    /** Every recorded archive, newest first. */
    fun entries(): List<BackupRecord> {
        val raw = prefs.getString(KEY_RECORDS, null) ?: return emptyList()
        return (parse(raw) ?: emptyList()).sortedByDescending { it.at }
    }

    /**
     * Records [result] when it is a successful export, and nothing when it is
     * not — the success-branch gate, here rather than at the call site so a
     * failed export cannot leave a row by accident of where it was called.
     *
     * [bytes] comes from the result itself; [at] is injectable for tests that
     * need the retention order to be theirs. After the append, the oldest rows
     * past the newest [keep] are dropped.
     */
    fun record(
        result: DataDirBackup.Result,
        name: String,
        uri: String,
        at: Long = System.currentTimeMillis(),
        keep: Int = DEFAULT_KEEP,
    ) {
        val exported = result as? DataDirBackup.Result.Exported ?: return
        val entry = BackupRecord(name = name, uri = uri, bytes = exported.bytes, at = at)
        val kept = (entries() + entry)
            .sortedBy { it.at }
            .takeLast(keep.coerceAtLeast(0))
        write(kept)
    }

    private fun write(list: List<BackupRecord>) {
        // Same refusal as DataDirStore.write: a blob that will not parse at all
        // reads as empty, and replacing the operator's whole history with this
        // write would let one malformed character erase every row. The bytes
        // stay where they were until something reads them deliberately.
        val raw = prefs.getString(KEY_RECORDS, null)
        if (raw != null && parse(raw) == null) return
        val array = JSONArray()
        list.forEach { record ->
            array.put(
                JSONObject().apply {
                    put("name", record.name)
                    put("uri", record.uri)
                    put("bytes", record.bytes)
                    put("at", record.at)
                },
            )
        }
        prefs.edit().putString(KEY_RECORDS, array.toString()).apply()
    }

    /**
     * Parses a stored blob, or null when it will not parse at all.
     *
     * A malformed single row is dropped, not fatal: one bad row must not take
     * the readable ones with it.
     */
    private fun parse(raw: String): List<BackupRecord>? = runCatching {
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { i ->
            val obj = array.optJSONObject(i) ?: return@mapNotNull null
            BackupRecord(
                name = obj.optString("name"),
                uri = obj.optString("uri"),
                bytes = obj.optLong("bytes"),
                at = obj.optLong("at"),
            )
        }
    }.getOrNull()

    internal companion object {
        const val KEY_RECORDS = "records"

        /** How many archives the registry keeps before it drops the oldest. */
        const val DEFAULT_KEEP = 20
    }
}