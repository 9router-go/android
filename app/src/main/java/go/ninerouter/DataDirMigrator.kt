package go.ninerouter.app

import android.content.Context

import java.io.File
import java.io.IOException

/**
 * Moves a gateway installation from one data directory to another.
 *
 * Why this exists: switching the active folder used to start the gateway against
 * an empty one, and the dashboard came back with no providers, no API keys and
 * no usage history. Nothing was deleted - the data was still in the old folder -
 * but from the operator's side it had vanished, and there was no way back to it
 * that did not involve knowing which folder to re-pick. Switching folders is
 * therefore a *move*, not a change of pointer.
 *
 * The gateway is stopped before this runs and restarted after it, by the caller.
 * Copying a live SQLite database is the one thing that must not be done here: the
 * `-wal` and `-shm` sidecars are part of the database's current state, and a
 * half-applied write-ahead log produces a file that opens but is corrupt.
 */
object DataDirMigrator {

    private const val TAG = "DataDirMigrator"

    /**
     * Files that belong to the installation and must move with it.
     *
     * `db/` holds the SQLite database and its WAL sidecars. `machine-id` and
     * `auth/` hold the two files the gateway derives its CLI token from - if
     * they do not move, the destination derives a *different* token and every
     * authenticated request against the new folder fails. `uploads/` holds
     * operator-supplied assets referenced by URL from the database.
     *
     * `tunnel/state.json` is the tunnel identity (without it the gateway mints
     * a new shortId and a buyer's public URL stops resolving) and
     * `jwt-secret` signs every dashboard session (without it every session is
     * invalidated). Both live under DATA_DIR beside `db`, and the caller
     * deletes the source after a move, so a file left behind is a file gone.
     *
     * Everything else is left where it is. In particular `run/` is deliberately
     * not moved: a pid file and a log describing a process that no longer exists
     * would make the next start believe a daemon is already running.
     */
    private val MOVABLE =
        listOf("db", "machine-id", "auth", "uploads", "tunnel", "jwt-secret")

    /** The outcome of a move, so the caller can tell the operator what happened. */
    sealed interface Result {
        /** Everything moved, and the destination is a complete installation. */
        data object Moved : Result
        /** Nothing to move - the source had no database yet. */
        data object NothingToMove : Result
        /**
         * The move failed. The source is untouched, and the destination keeps
         * everything it already held: the rollback removes only what this run
         * created.
         */
        data class Failed(val reason: String) : Result
    }

    /**
     * One path this run wrote into the destination.
     *
     * [preexisting] is what makes the rollback safe: a path the destination
     * already had is not this run's to remove, even though the copy wrote over
     * it. Deleting it would destroy the destination's own data instead of
     * undoing this run's work.
     */
    internal data class Written(val path: File, val preexisting: Boolean)

    /**
     * What a failed move's rollback deletes.
     *
     * The destructive half of the migrator, kept as a pure function because the
     * decision is the contract and the effects are the device's. Two rules:
     * a path the destination already owned is never a target, and the order is
     * reversed so a directory is only emptied once its children are gone.
     *
     * The rollback used to be `to.deleteRecursively()`, which removed the whole
     * destination - including the installation an operator was switching *back*
     * to, and every unrelated file beside it. A failed move then left them with
     * neither copy.
     */
    internal fun rollbackTargets(written: List<Written>): List<File> =
        written.filterNot { it.preexisting }.asReversed().map { it.path }

    /**
     * Copies the installation at [from] to [to].
     *
     * Copy rather than move, and deliberately so. A move that fails halfway
     * (SD card pulled, storage full, app killed) leaves the destination missing
     * files and the source already gone. A copy that fails halfway leaves the
     * source intact, so the operator can retry or switch back, and the caller
     * removes the source only once the copy is complete.
     *
     * A copy that fails halfway also has to leave the *destination* no worse
     * than it was: the rollback removes only the paths this run created, never
     * the folder's own files. See [rollbackTargets].
     *
     * Returns [Result.Failed] rather than throwing: the caller is a UI path and
     * needs a sentence, not a stack trace.
     */
    fun migrate(from: File, to: File): Result {
        if (from == to) {
            // A directory moved onto itself has not moved, and the callers
            // believe a Moved: SettingsFragment.runMigration deletes the
            // "source" in its Moved branch, which here is the destination
            // itself - the live installation. Refuse, so the failure mode
            // stays "nothing happened".
            return Result.Failed("the source and destination are the same directory")
        }
        val sourceDb = File(from, "db")
        val moved = mutableListOf<String>()
        val written = mutableListOf<Written>()
        try {
            // A spelling is not a place. Two paths that are different strings
            // can resolve to one directory - `/sdcard` is a symlink to
            // `/storage/emulated/0` - and the check above, being a string
            // compare, cannot see that. The caller deletes the source after a
            // Moved, so two spellings of one directory make that delete
            // destroy the installation the operator just switched to; worse,
            // the copy itself copies every file onto itself through the
            // second spelling, which truncates it to zero bytes and then
            // copies nothing back. A destination nested inside the source is
            // the same disaster through the same caller. Both are resolved
            // paths here, so the guard holds for the place, not the spelling.
            val fromResolved = from.canonicalFile
            val toResolved = to.canonicalFile
            if (fromResolved == toResolved) {
                return Result.Failed("the source and destination are the same directory")
            }
            if (toResolved.path.startsWith(fromResolved.path + File.separator)) {
                return Result.Failed("the destination is inside the source directory")
            }
            if (!sourceDb.isDirectory) {
                // A folder that was picked but never used. There is nothing to
                // carry over, and saying so is better than silently creating an
                // empty installation that looks like a fresh one.
                return Result.NothingToMove
            }
            written += Written(to, preexisting = to.exists())
            to.mkdirs()
            MOVABLE.forEach { name ->
                val src = File(from, name)
                if (src.exists()) {
                    copyTree(src, File(to, name), written)
                    moved += name
                }
            }
            if (moved.none { it == "db" }) return Result.NothingToMove
            return Result.Moved
        } catch (e: IOException) {
            AppLog.e(TAG, "migrate $from -> $to failed after $moved", e)
            // Best-effort rollback: remove only the paths this run created.
            // The destination may already hold an installation of its own, and
            // the folder is not ours to delete - so the half-copied files go
            // and what was already there stays.
            val targets = rollbackTargets(written)
            targets.forEach { path -> runCatching { path.deleteRecursively() } }
            AppLog.w(
                TAG,
                "rollback removed ${targets.size} path(s) and kept " +
                    "${written.size - targets.size} the destination already had",
            )
            return Result.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Recursive copy that creates parent directories.
     *
     * `File.copyRecursively` would do, but it swallows failures on individual
     * files and reports only that *something* failed, which is not enough to
     * tell the operator which part of the installation is incomplete. Walking
     * the tree and copying file by file keeps the failure specific.
     */
    private fun copyTree(src: File, dest: File, written: MutableList<Written>) {
        val preexisting = dest.exists()
        if (src.isDirectory) {
            dest.mkdirs()
            written += Written(dest, preexisting)
            src.listFiles()?.forEach { child ->
                copyTree(child, File(dest, child.name), written)
            }
        } else {
            src.copyTo(dest, overwrite = true)
            written += Written(dest, preexisting)
        }
    }

    /**
     * The destination a switch would create, before anything is written.
     *
     * Used by the UI to warn the operator that a move is about to happen, and
     * by tests to assert the source is untouched on failure.
     */
    fun wouldMove(context: Context, from: File, to: File): Boolean =
        from != to && File(from, "db").isDirectory

    /** True when [dir] looks like an installation the gateway has already used. */
    fun hasInstallation(dir: File): Boolean = File(dir, "db").isDirectory
}
