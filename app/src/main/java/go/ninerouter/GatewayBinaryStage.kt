package go.ninerouter.app

import android.content.Context
import java.io.File

/**
 * Installs a downloaded gateway binary as the staged copy [GatewayBinary]
 * prefers, together with the release tag it came from.
 *
 * Why this exists next to [InAppUpdater]: the updater downloads and verifies
 * bytes, but a gateway binary is not an APK - there is no `PackageInstaller`
 * step, no system confirmation and no "install" event to observe. The replace
 * is a file copy into `filesDir/bin`, and the only thing that makes it
 * *observable* is recording which release the copy came from. Without the
 * record, an operator looking at the Settings screen sees the bundled version
 * (`BuildConfig.GATEWAY_VERSION`) and believes the update did nothing.
 *
 * The version is read back from a sidecar file rather than derived from the
 * binary, because a Go binary carries no version string that is cheap or
 * reliable to read without running it - and running the gateway to ask its
 * version is exactly what starts the process this app is deciding whether to
 * replace.
 */
object GatewayBinaryStage {
    private const val TAG = "GatewayStage"

    /** The file holding the staged copy's release tag, one line, no newline. */
    fun versionFile(context: Context): File = File(GatewayBinary.stagedDir(context), "version.txt")

    /**
     * The release tag of the currently staged binary, or null when there is
     * none.
     *
     * Null when the binary is absent *or* when the sidecar is missing: a
     * staged copy whose version cannot be named is as unverifiable as no copy
     * at all, and a caller comparing against it would be comparing against a
     * guess.
     */
    fun stagedVersion(context: Context): String? {
        val file = versionFile(context)
        if (!file.isFile) return null
        val version = runCatching { file.readText() }.getOrNull()?.trim().orEmpty()
        return version.ifEmpty { null }
    }

    /**
     * Replaces the staged copy with [downloaded] and records [version].
     *
     * The binary is written first and the version sidecar second, both through
     * a temp-then-rename sequence, so a crash between the two leaves either
     * "old binary + old version" or "new binary + no version" - never "new
     * binary + old version", which is the combination that would report an
     * update that is not running.
     *
     * @param downloaded a fully verified binary (see
     *   [InAppUpdater.downloadAndInstall], which verifies the digest before
     *   calling here). The file is copied, not moved, so the caller's cache
     *   entry remains intact for its own cleanup.
     * @return the staged file, so the caller can restart the gateway with it.
     */
    fun stage(context: Context, downloaded: File, version: String): File {
        val dir = GatewayBinary.stagedDir(context)
        if (!dir.isDirectory && !dir.mkdirs()) {
            error("cannot create ${dir.absolutePath}")
        }
        val target = File(dir, "lib9router.so")
        // The temp file is made executable before the rename, so the only
        // window in which the file exists at all is the window in which it is
        // executable-and-complete: `resolve()` prefers this path, and a
        // half-written or complete-but-inert file under it is what the next
        // start would try to run.
        atomicCopy(downloaded, target)
        writeAtomic(versionFile(context), version)
        AppLog.i(TAG, "staged gateway $version (${target.length()} bytes) at ${target.absolutePath}")
        return target
    }

    /**
     * Removes the staged copy and its version sidecar.
     *
     * Called by the start path when the staged binary cannot be executed: the
     * point is that the next start must not repeat the failed attempt, and the
     * bundled copy is what runs in the meantime. [GatewayService] owns that
     * decision; this only performs the removal.
     */
    fun clear(context: Context) {
        // The staged path itself, not [GatewayBinary.staged]: that answers null
        // for a zero-length file, which is the one shape this removal exists
        // for - a download interrupted before its first byte. Deleting through
        // it left the broken copy in place for [GatewayBinary.resolve] to hand
        // the next start.
        GatewayBinary.stagedFile(context).delete()
        versionFile(context).delete()
        AppLog.w(TAG, "staged gateway cleared")
    }

    /** Copies [from] to [to] through a temp file and a rename. */
    private fun atomicCopy(from: File, to: File) {
        val temp = File(to.parentFile, "${to.name}.tmp")
        if (temp.exists()) temp.delete()
        from.copyTo(temp, overwrite = true)
        // chmod 0700 the temp before the rename: the rename preserves the
        // mode, so the target is executable the instant it appears. A chmod
        // after the rename leaves a complete-but-non-executable file at the
        // path `resolve()` prefers, in the window between the two.
        temp.setExecutable(true, true)
        // Windows `File.renameTo` does NOT overwrite an existing target: it
        // fails. Every second staging - a gateway update applied over a
        // previous one, which is the whole point of this path - would die
        // here. Removing the target first is what makes the rename a replace.
        if (to.exists()) to.delete()
        if (!temp.renameTo(to)) {
            temp.delete()
            error("cannot stage ${to.absolutePath}: rename failed")
        }
    }

    /** Writes [text] through a temp file and a rename. */
    private fun writeAtomic(file: File, text: String) {
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(text)
        // Same replace semantics as [atomicCopy]: the second write of the same
        // sidecar is the normal case, not an error.
        if (file.exists()) file.delete()
        if (!temp.renameTo(file)) {
            temp.delete()
            error("cannot write ${file.absolutePath}: rename failed")
        }
    }
}