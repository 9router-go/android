package go.ninerouter.app

import android.content.Context

import java.io.File

/**
 * Resolves the executable gateway binary.
 *
 * Two locations, in order of preference:
 *
 * 1. **`filesDir/bin/lib9router.so`** — the copy [GatewayBinaryStage] downloaded
 *    from a release. Preferred because it is the only one this app can replace
 *    without a new APK.
 * 2. **`nativeLibraryDir/lib9router.so`** — the copy the installer extracted.
 *
 * Why both exist, and why the archive directory cannot be the only one:
 * an app cannot `exec()` a file it did not ship, on any API level since 29 —
 * the app's own home directory is write-xor-execute (`W^X`). That is what
 * `build.gradle`'s `targetSdk 28` comment records: targeting 28 leaves the
 * process in the `untrusted_app_27` SELinux domain, which still grants
 * `execute` on the app's data directory, and the failure otherwise is `EACCES`
 * at `ProcessBuilder.start()` after extraction and `chmod` — measured on a
 * Redmi 4 running Android 10 with the same bytes that ran fine from
 * `nativeLibraryDir`.
 *
 * A staged copy is therefore *not* guaranteed to run. [GatewayService] is
 * what discovers that: it tries the staged path and falls back to the bundled
 * one on `EACCES`, deleting the staged copy so the next start does not repeat
 * the failed attempt. An app that raised its `targetSdk` to 29+ without also
 * keeping that fallback would have turned one in-place gateway update into a
 * permanently broken install.
 *
 * There is nothing to extract or chmod here for the bundled copy: the
 * installer did both.
 */
object GatewayBinary {
    private const val TAG = "GatewayBinary"

    private const val LIB_NAME = "lib9router.so"

    /**
     * The staged copy's directory, under the app's private storage.
     *
     * `filesDir` rather than `cacheDir`: a staged gateway must survive a cache
     * clear (the operator clearing storage to reclaim space has not asked to
     * downgrade the gateway), and it must survive a reboot, which `cacheDir`
     * does not guarantee.
     */
    fun stagedDir(context: Context): File = File(context.filesDir, "bin")

    /** The staged copy's path, whether or not it holds a usable binary yet. */
    internal fun stagedFile(context: Context): File = File(stagedDir(context), LIB_NAME)

    /** The staged copy, or null when none has been downloaded. */
    fun staged(context: Context): File? {
        val file = stagedFile(context)
        // The execute bit is part of "usable": a staged copy whose chmod failed
        // (an interrupted staging, a filesystem that refused the mode) would
        // otherwise be the one [resolve] hands the start, and the EACCES is
        // only discovered at exec — where the fallback deletes the copy and
        // loses an update that may have been fine. Treating it as absent runs
        // the bundled copy and leaves the file for the next attempt to
        // diagnose. Whether exec() is *permitted* is still SELinux's call and
        // cannot be predicted from the mode; this only refuses a file the mode
        // already says is inert.
        return if (file.isFile && file.length() > 0 && file.canExecute()) file else null
    }

    /**
     * Returns the executable gateway file: the staged copy when there is one,
     * the bundled copy otherwise.
     *
     * @throws IllegalStateException when the bundled library is missing or not
     *   executable. Both mean the APK is malformed, and a silent retry would
     *   only turn that into a blank WebView with no explanation.
     */
    fun resolve(context: Context): File {
        // The staged copy is preferred, and [GatewayService] is what proves it
        // can be executed: an EACCES there falls back to `bundled` and deletes
        // the staged file, so this never returns a copy that cannot run twice.
        return staged(context) ?: bundled(context)
    }

    /**
     * The copy the installer placed in `nativeLibraryDir`.
     *
     * Also the fallback [resolve] returns, and the one a start path retries with
     * when the writable copy cannot be executed. That cannot be predicted from
     * the file's mode: whether `exec()` is permitted is decided by SELinux for
     * the whole directory, so the only way to find out is to try.
     */
    fun bundled(context: Context): File {
        val dir = context.applicationInfo.nativeLibraryDir
        val file = File(dir, LIB_NAME)

        if (!file.isFile) {
            throw IllegalStateException(
                "gateway library missing from nativeLibraryDir=$dir",
            )
        }
        if (!file.canExecute()) {
            throw IllegalStateException("gateway library is not executable: ${file.absolutePath}")
        }

        AppLog.i(TAG, "gateway library: ${file.absolutePath} (${file.length()} bytes)")
        return file
    }

    /**
     * The Android ABI this install can run, as the release assets are named.
     *
     * `arm64-v8a` → `arm64`, `x86_64` → `amd64`. Read from the first supported
     * ABI the device reports rather than from `Build.SUPPORTED_ABIS[0]` alone,
     * because a device lists the ABIs it can run in preference order and the
     * APK's own primary ABI is the one the installer chose.
     *
     * Returns null for an ABI with no published gateway build: the assets are
     * built by `make cross`, which has no 32-bit ARM target because the gateway
     * needs cgo there. A caller must treat null as "this device cannot take a
     * gateway update" rather than pick a neighbouring architecture.
     */
    fun assetArch(): String? {
        // `Build.SUPPORTED_ABIS` is the ordered list of ABIs this device can
        // run, best first. The first entry with a published gateway build is the
        // one the APK's own library was extracted for, because the installer
        // picks from the same list.
        for (abi in android.os.Build.SUPPORTED_ABIS.orEmpty()) {
            when (abi.lowercase()) {
                "arm64-v8a", "arm64" -> return "arm64"
                "x86_64", "amd64" -> return "amd64"
            }
        }
        return null
    }
}
