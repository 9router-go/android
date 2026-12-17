package go.ninerouter.app

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One saved data directory.
 *
 * A location is not always a path: a folder chosen through the system picker is
 * a content URI, and the app may only reach it through the persisted tree grant
 * that came with it. [path] holds whichever form this entry was created with,
 * and [isContentUri] is what tells the two apart - the gateway process is
 * handed a real filesystem path, so a content-URI entry has to be resolved to
 * one before it can be used at all (see [resolvePath]).
 */
data class DataDirEntry(
    val id: String,
    /** A display name, always writable by the operator. */
    val label: String,
    /**
     * Either an absolute filesystem path, or a document id under a content tree.
     * Never blank for an entry that is usable.
     */
    val path: String,
    /** True when [path] is a SAF tree document id rather than a filesystem path. */
    val isContentUri: Boolean,
    /** The entry the gateway starts with. Exactly one is expected to be active. */
    val active: Boolean,
    /**
     * When this entry was last the active one, in epoch milliseconds, or 0 when
     * it never has been.
     *
     * Separately from [active] because "is in use" and "was last used" answer
     * different questions: the rows are listed most-recently-used second, so an
     * operator thinning a long list can see which folders went stale rather than
     * having to remember - and removing a stale location is the safer of two
     * removals. A default of 0 rather than "now" keeps an entry added but never
     * selected at the bottom, which is where it belongs.
     */
    val lastUsedAt: Long = 0L,
) {
    /**
     * A name for the list row, shortened so a long SAF id does not push the
     * row's other controls off the screen.
     *
     * A SAF document id is not a path an operator recognises - `raw:/storage/
     * emulated/0/Download/9router` names a grant, not a place. The last segment
     * is what they picked the folder *by*, so that is what the row shows;
     * `takeLast` alone would leave a row labelled with the tail of a URI, which
     * reads as blank.
     */
    fun displayLabel(): String = when {
        label.isNotBlank() -> label
        else -> path.substringAfterLast('/').substringAfterLast(':')
            .ifBlank { path.takeLast(48) }
    }
}

/**
 * The operator's data directories, and which one the gateway is using.
 *
 * This exists because "where does the gateway keep its database" is a question
 * with more than one answer: the default app-private folder, a second folder on
 * internal storage, and a folder the operator picked from an SD card or a
 * network share. Replacing one path with another answers it badly - the operator
 * loses the old location's data silently, and cannot say afterwards which of the
 * two folders a running gateway was actually using.
 *
 * Stored as one JSON array under a single key, the same shape and for the same
 * reason as a profile store: the set is small, and a single blob keeps the
 * read-modify-write atomic under the lock SharedPreferences already takes.
 */
class DataDirStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("data_dir_store", Context.MODE_PRIVATE)

    /** Every saved location, in the order they were added. */
    fun entries(): List<DataDirEntry> {
        val raw = prefs.getString(KEY_ENTRIES, null) ?: return emptyList()
        return parse(raw) ?: emptyList()
    }

    /** The entry the gateway uses, or null when nothing is saved yet. */
    fun active(): DataDirEntry? = entries().firstOrNull { it.active }

    /**
     * The directory the gateway is actually using, resolved the same way
     * [GatewayService] resolves it.
     *
     * Two states answer differently. When nothing is active - the first launch,
     * or the operator's explicit return to the app-private folder - the
     * fallback is the right answer: on the first launch the gateway has already
     * created its credential files under `filesDir/data`, and a caller that
     * resolved to null would read an empty token from a gateway that is running
     * fine. But an entry the store still lists as active is not that state:
     * answering the fallback for it would silently re-point the gateway, its
     * token and every screen at a directory the list does not show as active.
     * So the entry's own folder comes back instead - unresolvable, which is
     * what makes the callers' existing failure paths (a start that cannot
     * chdir, a migration that cannot read `from`, an export that finds no
     * database) report it, the way switchLocation already reports an
     * unreachable destination. Every screen that derives the CLI token needs
     * this answer, so it lives here rather than being repeated at each call
     * site.
     */
    fun effectiveDir(context: Context): File {
        val active = active() ?: return fallbackDir(context.filesDir)
        return active.resolveDir(context)
            ?: active.intendedDir(context)
            // The entry names no folder at all (no external storage to resolve
            // a content-URI entry into): the default is the only representable
            // answer left, and a fresh directory a gateway could start in is
            // worse than the old silence.
            ?: fallbackDir(context.filesDir)
    }

    fun add(
        label: String,
        path: String,
        isContentUri: Boolean,
        activate: Boolean = true,
    ): DataDirEntry {
        // Picking a folder that is already listed returns the existing entry
        // instead of adding a second row for it. Both rows resolve through
        // [resolveDir] to the same directory, so the list would show two
        // locations that are one database, and tapping either would move the
        // same data - a screen that cannot tell the operator which is real.
        // The comparison is by resolved directory, not by spelling: /sdcard/9router
        // and /storage/emulated/0/9router are one directory through /sdcard's
        // symlink, and deduping on the raw strings would keep a row per spelling
        // while [resolveDir] points both at one database. A content URI is not a
        // filesystem path, so its entries keep the raw comparison.
        // The returned entry is also made active: a re-pick is the operator
        // saying "use this one", and returning the stored row with its old
        // active flag would make tapping an already-listed folder do nothing
        // at all - which is how it read when the row was de-selected before.
        entries().firstOrNull { existing ->
            if (existing.isContentUri || isContentUri) {
                existing.path == path
            } else {
                canonicalPathOf(existing.path) == canonicalPathOf(path)
            }
        }?.let { existing ->
            // `activate=false` is the one caller that must not re-point the
            // gateway: restoring a saved location re-reads the row that is
            // already there, and taking the active mark off the operator's
            // current choice is the opposite of what that gesture means.
            // An already-active row is stamped too: the rows are listed
            // most-recently-used, and a re-pick by an operator who tapped a
            // folder that is already in use is still "use this one" - without
            // the stamp the gesture is invisible and their last choice sinks.
            // setActive is idempotent for the active mark, so the row being
            // active is not a reason to skip it.
            if (activate) setActive(existing.id)
            return existing.copy(active = existing.active || activate)
        }

        // A duplicate label is suffixed, not rejected. Two entries with the same
        // name are legal - the same folder name on two volumes, or the same
        // app-storage label reached twice through different paths - and the list
        // shows labels, so identical rows cannot be told apart when there are
        // twenty of them. The suffix makes them distinct on screen while the
        // stored label keeps the name the operator recognises.
        val entriesNow = entries()
        val distinctLabel = nextFreeLabel(entriesNow, label)

        // A new entry becomes the active one: an operator who just picked a
        // folder means to use it. Exactly one active is maintained here so a
        // later read cannot find two and have to guess. The restored list is
        // the exception - there the caller has named the row to keep active,
        // and every entry around it must stay as it was.
        val entry = DataDirEntry(
            // A random id, not a timestamp: two folders picked in the same
            // millisecond would otherwise collide, and every entry that resolves
            // by name would then have to share one directory.
            id = java.util.UUID.randomUUID().toString(),
            label = distinctLabel,
            // The canonical form, so the row is stored against the directory it
            // resolves to rather than the spelling it was picked by: the gateway
            // opens this path, and a later re-pick through the symlinked alias
            // then compares identical spellings on both sides.
            path = if (isContentUri) path else canonicalPathOf(path),
            isContentUri = isContentUri,
            active = activate,
        )
        val others = entriesNow.map { it.copy(active = it.active && !activate) }
        write(others + entry)
        return entry
    }

    /**
     * The first `label`, `label #2`, `label #3`… that no existing entry uses.
     *
     * The suffix is what keeps a long list readable: [DataDirEntry.displayLabel]
     * reads the stored label first, so two rows labelled "Documents" are
     * indistinguishable even though they point at different directories.
     *
     * The number is not durable identity - it is a label like any other, so when
     * an entry is removed the name it held becomes available and the next arrival
     * takes it. That is deliberate: holding suffixes back would leave permanent
     * gaps in the list for a numbering nobody asked to remember, and the entry's
     * stored id, not its label, is what a click actually resolves through.
     */
    private fun nextFreeLabel(existing: List<DataDirEntry>, label: String): String {
        if (existing.none { it.label == label }) return label
        var n = 2
        while (existing.any { it.label == "$label #$n" }) n++
        return "$label #$n"
    }

    /**
     * Makes [id] the active entry, stamping it as used now.
     *
     * The previous entry is kept, not replaced: switching back to the folder the
     * gateway used before has to be one tap, and re-picking a folder the app
     * already holds a grant for is a round trip through the system picker.
     *
     * The stamp is what makes "most recently used" readable in the list, and it
     * is taken here rather than at the gesture so a restore that deliberately
     * does not change the active mark also does not claim the row was used.
     *
     * An id no entry holds changes nothing. The map below marks every other
     * entry inactive, so a miss written anyway would leave the store with
     * nothing active - and [effectiveDir] falls back to the app-private
     * folder, the next start reads a different DATA_DIR, regenerates the
     * machine-id and every screen answers 401. The one caller passes an id
     * captured before an async confirm, so a miss is reachable.
     */
    fun setActive(id: String, now: Long = System.currentTimeMillis()) {
        val current = entries()
        if (current.none { it.id == id }) return
        write(
            current.map { entry ->
                when (entry.id == id) {
                    true -> entry.copy(active = true, lastUsedAt = now)
                    false -> entry.copy(active = false)
                }
            },
        )
    }

    /**
     * Clears the active mark on every entry, restoring the app-private default.
     *
     * [effectiveDir] falls back to the default folder when nothing is active,
     * so this is how "use only the app's own storage" is expressed: the entries
     * stay listed and can be switched back to, and no folder is deleted.
     * Selecting the default used to be unreachable — [setActive] needs an id, and
     * the default has no entry — which left an operator who wanted one location
     * with no way to get back to it.
     */
    fun clearActive() {
        write(entries().map { it.copy(active = false) })
    }

    fun remove(id: String) {
        val remaining = entries().filterNot { it.id == id }
        // Removing the active entry leaves nothing active, so the first
        // remaining one takes over. Leaving it empty would silently fall back to
        // the default on the next start, which is not what the operator chose.
        val next = if (remaining.none { it.active } && remaining.isNotEmpty()) {
            listOf(remaining.first().copy(active = true)) + remaining.drop(1)
        } else {
            remaining
        }
        write(next)
    }

    private fun write(list: List<DataDirEntry>) {
        // A blob that will not parse at all reads as empty, so this write would
        // replace the operator's whole stored list with the new one - one
        // malformed character erasing every saved data directory. Refuse
        // instead: the bytes stay where they were until something reads them
        // deliberately, and every write the store would have made is refused
        // with them. A malformed single row inside a parseable blob is a
        // different case - it is dropped by [parse], not fatal here.
        val raw = prefs.getString(KEY_ENTRIES, null)
        if (raw != null && parse(raw) == null) return
        val array = JSONArray()
        list.forEach { entry ->
            array.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("label", entry.label)
                    put("path", entry.path)
                    put("contentUri", entry.isContentUri)
                    put("active", entry.active)
                    put("lastUsedAt", entry.lastUsedAt)
                },
            )
        }
        prefs.edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    /**
     * Parses a stored blob, or null when it will not parse at all.
     *
     * A malformed single row is dropped here, not fatal: one bad entry must
     * not take the readable ones with it. A blob that fails the whole-array
     * parse is a different thing - it is the operator's only copy of their
     * list, so it is reported as unreadable rather than read as empty, and
     * [write] refuses to replace it with this read's empty interpretation.
     */
    private fun parse(raw: String): List<DataDirEntry>? = runCatching {
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { i ->
            val obj = array.optJSONObject(i) ?: return@mapNotNull null
            DataDirEntry(
                id = obj.optString("id"),
                label = obj.optString("label"),
                path = obj.optString("path"),
                isContentUri = obj.optBoolean("contentUri"),
                active = obj.optBoolean("active"),
                // Absent for every entry saved before this field existed, and
                // `optLong` reports 0 rather than failing, so an old list
                // reads back whole instead of dropping its rows.
                lastUsedAt = obj.optLong("lastUsedAt"),
            )
        }
    }.getOrNull()

    internal companion object {
        const val KEY_ENTRIES = "entries"

        /**
         * The app-private directory used when the operator has picked nothing.
         *
         * Split from [effectiveDir] so the fallback itself is testable on the
         * JVM: the rule it pins - "no saved entry must still resolve, to the
         * same folder the gateway starts with" - is the invariant that broke
         * when CliToken resolved to null while GatewayService resolved to
         * `filesDir/data`, and a pure function is the only way to pin it
         * without an emulator.
         */
        internal fun fallbackDir(filesDir: File): File =
            File(filesDir, "data").apply { mkdirs() }
    }
}

/**
 * The path resolved to the directory it names, or the raw string when
 * resolution fails.
 *
 * [File.getCanonicalFile] follows symlinked parents (/sdcard is one link to
 * /storage/emulated/0) and normalises spelling, so two strings that name one
 * directory compare equal; the fallback keeps a path the filesystem refuses
 * to resolve comparable as itself instead of crashing [add].
 */
private fun canonicalPathOf(path: String): String =
    runCatching { File(path).canonicalFile.path }.getOrDefault(path)

/**
 * Resolves a stored entry to a directory the gateway process can open.
 *
 * This is the part that makes an SD-card or network folder usable at all, and
 * it is where an unsafe implementation would quietly hand the gateway a path it
 * cannot write to.
 *
 * A content-URI entry cannot be passed to a child process as `DATA_DIR`: the
 * grant belongs to this app's process, and the Go binary has no way to call
 * back into the content resolver. The only way to use such a folder is a
 * real filesystem path, which on Android means the app's own external storage
 * (`/sdcard/Android/data/<pkg>/...`) - a location that needs no grant, is
 * reachable from a child process, and is still app-private.
 *
 * So this function resolves content-URI entries to the app's external files dir
 * and carries the picked folder's *name* across, rather than pretending the
 * content URI is a path. That keeps the operator's intent (a folder with that
 * name) without promising a location the gateway cannot open. It returns null
 * when nothing usable can be resolved, and the caller shows that rather than
 * starting a gateway that fails on its first database open.
 */
fun DataDirEntry.resolveDir(context: Context): File? =
    intendedDir(context)?.takeIf { it.isDirectory || it.mkdirs() }

/**
 * The folder [resolveDir] would create for this entry, without touching disk.
 *
 * Extracted from [resolveDir] so [DataDirStore.effectiveDir] can name the
 * folder an entry points at even when creating it fails: an entry whose folder
 * cannot be resolved still names one, and the store answers with that folder
 * rather than silently substituting the default. Null only when the entry
 * names nothing - a content-URI entry with no external storage at all.
 */
internal fun DataDirEntry.intendedDir(context: Context): File? {
    if (!isContentUri) return File(path)
    // The picked tree's display name is the last path segment of the document
    // id; keeping it preserves the operator's label in a location the child
    // process can actually reach.
    val name = Uri.decode(path).substringAfterLast('/').substringAfterLast(':')
        .ifBlank { "data" }
        // A volume can hold two folders with the same name - "Documents" on the
        // SD card and in Downloads - and the resolved target is a directory
        // name, so a collision would point two entries at one database. The
        // suffix makes them distinct; the operator sees it in the row's label,
        // so the mapping is not a hidden one.
        .let { disambiguate(context, it) }
    val external = context.getExternalFilesDir(null) ?: return null
    return File(external, name)
}

/**
 * Resolves the directory name for a content-uri entry, keeping it distinct from
 * every other entry's.
 *
 * A volume can hold two folders with the same name - "Documents" on the SD card
 * and in Downloads - and the resolved target is a directory name, so a collision
 * would point two entries at one database. The suffix makes them distinct, and
 * the operator sees it in the row's label, so the mapping is not a hidden one.
 *
 * The order is what makes it work. Comparing each entry against the others'
 * *raw* names would give both of them `#2`: each sees a sibling called
 * "Documents", each renames itself, and neither notices the other did the same.
 * So the entries are ordered by id first - a stable, stored property - and the
 * first claims the plain name, the next gets `#2`, and so on. Two entries with
 * the same name on the same volume can therefore never resolve to one path.
 *
 * Path entries take part too: a path entry under the data root resolves to the
 * directory its last path segment names, which is the same target a content
 * entry carrying that name resolves to. A path entry never runs this function -
 * its resolution is fixed at `File(path)` - so it can never yield, and a
 * content entry sharing its name must shift by one whatever the id order says.
 */
private fun DataDirEntry.disambiguate(context: Context, name: String): String {
    val entries = runCatching { DataDirStore(context).entries() }.getOrDefault(emptyList())
    if (entries.isEmpty()) return name
    val pathClaim = entries.any {
        !it.isContentUri && it.path.substringAfterLast('/') == name
    }
    var suffix = 0
    entries
        .filter { it.isContentUri }
        .sortedBy { it.id }
        .forEach { other ->
            val otherName =
                Uri.decode(other.path).substringAfterLast('/').substringAfterLast(':')
                    .ifBlank { "data" }
            if (otherName == name) suffix++
            if (other.id == id) {
                val effective = suffix + if (pathClaim) 1 else 0
                return if (effective <= 1) name else "$name#$effective"
            }
        }
    return name
}

/** The document id a picked tree was granted, for display and de-duplication. */
fun treeDocumentId(uri: Uri): String =
    runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault(uri.toString())
