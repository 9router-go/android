package go.ninerouter.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Checks for a newer APK and installs it.
 *
 * This is not the gateway's updater. `internal/updater` on the Go side
 * self-replaces the binary it is running from, which is correct for a desktop
 * install and impossible for an APK: the running app's own file is owned by the
 * system, the new build has to be signed by the same key, and the swap has to go
 * through the package installer. So the two paths are separate on purpose.
 *
 * What is shared is the *source*: the GitHub Releases feed for this repository,
 * filtered by channel. The feed carries assets for every platform, and the one
 * this class looks for is the `9router-go.apk` asset. An asset that is missing
 * is reported as "no update", not as an error, because a release that ships
 * only desktop binaries is a release this device legitimately cannot take.
 */
class InAppUpdater(
    private val context: Context,
    /**
     * The release feed URL. Defaults to GitHub's; a seam for the test's
     * loopback stand-in, so a stall does not have to be produced against the
     * real feed.
     */
    private val releasesUrl: String = DEFAULT_RELEASES_URL,
) {
    private val client = OkHttpClient.Builder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * Where `SHA256SUMS.txt` is fetched from, without its `/releases/download/
     * <tag>/SHA256SUMS.txt` tail.
     *
     * The TelegramClient seam: the digest file's origin is a variable so a
     * test can point it at a loopback listener and assert the failure paths
     * without reaching GitHub.
     */
    var checksumsBaseUrl: String = "https://github.com/$REPO"

    /**
     * Looks for a newer APK than the one installed.
     *
     * [currentVersion] is the version the app was built with, passed in rather
     * than read from [android.content.pm.PackageInfo] because the two disagree
     * by design: the package version is `versionName` from Gradle, while the
     * gateway's own version string is embedded in the binary and carries the
     * `-exp` suffix that marks an experimental build. The comparison has to use
     * the string the release feed is keyed on.
     */
    suspend fun check(currentVersion: String): UpdateCheck = withContext(Dispatchers.IO) {
        val config = UpdateConfig(context)
        val releases = try {
            fetchReleases()
        } catch (e: Exception) {
            AppLog.w(TAG, "release feed unreachable", e)
            return@withContext UpdateCheck.Failed("Could not reach GitHub: ${e.message}")
        }

        // Every release this channel accepts, newest first. Filtered for an
        // installable APK only after the ordering, so that a channel whose
        // releases all lack an APK can still report what the newest one was.
        //
        // Ordered by [compare] rather than by tag string: `9router-go` publishes
        // `1.9.15-exp.16` and `1.9.15-exp.9`, and a string sort puts the older
        // `.9` first — which would offer a downgrade as an update.
        val onChannel = releases
            .filter { config.accepts(it.tagName) }
            // The tag the operator dismissed is not offered again, on either
            // path: filtering here keeps the newest-on-channel bookkeeping and
            // both selection lists downstream of the same decision.
            .filter { it.tagName != config.dismissedVersion }
            .sortedWith { a, b -> compare(b.tagName, a.tagName) }

        // An operator on the experimental channel follows the experimental
        // builds, not the newest release of any kind. Without this narrowing the
        // stable `1.9.16` outranks `1.9.16-exp.N` (stable is newer than the
        // same base's prerelease, per [compare]), so an experimental operator
        // was offered the stable build back and the newest `-exp.N` was never
        // detected — which is the reported "experimental versions are not found".
        // Preferring the channel's own builds fixes it; the stable fallback
        // only applies when no experimental release carries an installable APK.
        val withApk = onChannel.filter { it.androidAsset != null }
        val latest = when (config.channel) {
            UpdateConfig.CHANNEL_EXPERIMENTAL ->
                withApk.firstOrNull { it.tagName.contains("-exp", ignoreCase = true) }
                    ?: withApk.firstOrNull()
            else -> withApk.firstOrNull()
        } ?: return@withContext run {
            // No release on this channel carries an APK at all, so the question
            // becomes whether any of them carries a gateway binary — the update
            // this install *can* still take. It is answered here, in the same
            // early return, because splitting the two paths across separate
            // branches is what allowed the binary-only check to sit behind a
            // condition it could never satisfy.
            val apkless = onChannel.filter {
                it.androidAsset == null && it.gatewayBinaryAsset() != null
            }
            val binaryOnly = when (config.channel) {
                UpdateConfig.CHANNEL_EXPERIMENTAL ->
                    apkless.firstOrNull { it.tagName.contains("-exp", ignoreCase = true) }
                        ?: apkless.firstOrNull()
                else -> apkless.firstOrNull()
            }
            return@withContext resolveBinaryOnly(
                channel = config.channel,
                binaryOnly = binaryOnly,
                newestOnChannel = onChannel.firstOrNull()?.tagName ?: "(none)",
                current = currentVersion,
                staged = GatewayBinaryStage.stagedVersion(context),
                arch = GatewayBinary.assetArch() ?: "",
            )
        }

        if (!isNewer(latest.tagName, stagedOrBundledVersion(context, currentVersion))) {
            // Against the staged version, not only the bundled one: after a
            // binary-only update the feed's newest `-exp.N` is not newer than
            // what is already installed, and offering it again would tell the
            // operator to download a binary they are running. The version
            // reported is still the app's own: the staged tag names the
            // gateway binary, a different package, and travels in its own
            // field instead of masquerading as the APK's version.
            return@withContext UpdateCheck.UpToDate(
                currentVersion,
                GatewayBinaryStage.stagedVersion(context),
            )
        }

        // The digest file is a separate download, fetched only now that a real
        // update is on offer. Doing it during the feed parse would spend a
        // request on every release the operator is not going to take.
        val asset = latest.androidAsset ?: return@withContext UpdateCheck.Failed(
            "Release ${latest.tagName} reports no android-arm64 asset.",
        )
        // The digest file is a separate download, fetched only now that a real
        // update is on offer. Doing it during the feed parse would spend a
        // request on every release the operator is not going to take.
        // A fetch that fails is not a release that publishes nothing, and the
        // refusal the operator eventually reads has to name which of the two
        // it was - so the reason travels with the offer.
        var checksumFailure: String? = null
        val checksums = try {
            fetchChecksums(latest)
        } catch (e: Exception) {
            AppLog.w(TAG, "SHA256SUMS.txt fetch failed for ${latest.tagName}", e)
            checksumFailure = e.message ?: "fetch failed"
            null
        }
        val sha256 = latest.copy(checksumsBody = checksums).sha256For(asset.name)

        UpdateCheck.Available(
            version = latest.tagName,
            notes = latest.body?.take(2000) ?: "",
            downloadUrl = asset.url,
            sizeBytes = asset.size,
            sha256 = sha256,
            checksumFailure = checksumFailure,
        )
    }

    /**
     * Downloads the release's `SHA256SUMS.txt`, or returns null when the release
     * does not publish one.
     *
     * A missing digest is not an error: [downloadAndInstall] refuses the install
     * later with a message that names the reason, which is the same outcome but
     * at the moment the operator has already agreed to it.
     */
    private fun fetchChecksums(release: Release): String? = release.tagName.let { fetchChecksums(it) }

    /**
     * Fetches `SHA256SUMS.txt` for a release tag.
     *
     * Tag-based rather than asset-URL-based on purpose: the digest file is
     * published per release, so the URL is derived from the tag the caller
     * already holds. A binary-only update knows its tag from the same feed
     * entry the APK path reads, so both paths share one request shape.
     */
    private fun fetchChecksums(tag: String): String? {
        val request = Request.Builder()
            .url("$checksumsBaseUrl/releases/download/$tag/SHA256SUMS.txt")
            .build()
        val response = try {
            client.newCall(request).execute()
        } catch (e: Exception) {
            error("SHA256SUMS.txt fetch failed: ${e.message ?: e.javaClass.simpleName}")
        }
        response.use {
            // A 404 is the one answer that means the release publishes no
            // checksum file. A 5xx, a redirect that did not answer or a
            // network failure is the fetch failing, which reads to the
            // operator as a release-pipeline defect when it is reported as
            // if the file were absent - so it is surfaced with its reason.
            return when {
                it.code == 404 -> null
                !it.isSuccessful -> error("SHA256SUMS.txt fetch failed: HTTP ${it.code}")
                else -> it.body?.string()
            }
        }
    }
    /**
     * Downloads the APK and hands it to the system installer.
     *
     * The digest is verified *before* the install session is created, not after:
     * a session created from an unverified file is an install the operator
     * consented to on the strength of a version number alone. If the release
     * carries no checksum the download is refused, matching the Go updater's
     * rule for the same reason.
     *
     * The install itself is a user action — the system shows its own
     * confirmation — so this function returns once the session is committed and
     * the confirmation is the operator's to give.
     */
    suspend fun downloadAndInstall(
        url: String,
        expectedSha256: String?,
        checksumFailure: String? = null,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (expectedSha256.isNullOrBlank()) {
                    // The reason the digest is absent travels from the check:
                    // a fetch that failed is not a release that publishes
                    // nothing, and the operator reads the difference.
                    error(checksumFailure ?: "release carries no checksum; refusing to install")
                }
                val apk = download(url, expectedSha256)
                try {
                    installApk(apk)
                } finally {
                    // The cache entry was this install's scratch copy: once the
                    // session has the bytes, the file only collects. Deleting on
                    // every exit keeps a failed install from leaving its bytes too.
                    apk.delete()
                }
            }
        }

    /**
     * Downloads the gateway binary for a [BinaryOnly] release and stages it as
     * the copy the next start will run.
     *
     * The same rules as the APK path, applied to a different destination:
     *
     * - The digest is verified against the release's `SHA256SUMS.txt` *before*
     *   the file is staged, so a corrupt or substituted binary never becomes the
     *   one `GatewayBinary.resolve()` returns. A release that publishes no
     *   digest is refused rather than staged unverified.
     * - The download lands in `cacheDir` and the verified bytes are *copied* to
     *   `filesDir/bin` by [GatewayBinaryStage], so the cache entry can be
     *   removed on any later failure without touching the staged copy.
     *
     * The gateway is not restarted here. The staged binary takes effect on the
     * next start, and the caller decides whether that means a restart now (the
     * Settings screen offers one) or at the operator's next launch.
     */
    suspend fun downloadAndStageBinary(update: UpdateCheck.BinaryOnly): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val checksums = try {
                    fetchChecksums(update.version)
                } catch (e: Exception) {
                    error("${e.message ?: "fetch failed"}; refusing to stage")
                }
                // The release feed gives a URL, not an asset record, so the
                // digest lookup takes the name out of that URL - the same
                // name SHA256SUMS.txt keys on.
                val expected = publishedDigestFor(checksums, update.downloadUrl)
                    ?: error("release ${update.version} publishes no checksum; refusing to stage")
                val binary = download(update.downloadUrl, expected)
                try {
                    GatewayBinaryStage.stage(context, binary, update.version)
                } finally {
                    // stage copies, it does not move: the cache entry's only
                    // remaining job is to collect, so the stage removes it on
                    // every exit - a failed stage included.
                    binary.delete()
                }
            }
        }

    /**
     * Downloads [url] into this app's cache and returns the verified file.
     *
     * Internal as a seam: [InAppUpdaterDownloadTest] drives it directly to
     * prove two downloads never share one cache file.
     */
    internal fun download(url: String, expectedSha256: String): File {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("download failed: HTTP ${response.code}")
            val body = response.body ?: error("empty response body")
            // A name per download: two assets downloaded in flight - an APK
            // and a gateway binary, say - shared one fixed path, and each
            // verified its digest against whichever bytes landed last. The
            // caller (install or stage) deletes the file when it is done
            // with it, so the name is unique for the file's whole life.
            val target = File(context.cacheDir, "gateway-update-${System.nanoTime()}.bin")
            body.byteStream().use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output, DEFAULT_BUFFER_SIZE)
                }
            }
            val digest = sha256(target)
            if (!digest.equals(expectedSha256, ignoreCase = true)) {
                target.delete()
                error("checksum mismatch: expected $expectedSha256, got $digest")
            }
            return target
        }
    }

    /**
     * Commits the APK through the package installer.
     *
     * A fresh session per install, closed immediately after the write: a session
     * left open holds the APK's bytes and blocks a second update attempt until
     * the process dies. So a write that fails abandons the session instead of
     * leaving it open — [commitOrAbandon] owns that decision — because an
     * exception mid-install is exactly when nobody would clean it up otherwise:
     * the next update attempt then fails with a broken session and no way back
     * short of killing the process. The session name is fixed for the same
     * reason — two concurrent updates would each create a session and only one
     * could win.
     */
    private fun installApk(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL,
        ).apply {
            setSize(apk.length())
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            // The three session calls live behind [SessionSink] so the failure
            // path around them is testable on the JVM; the session itself, its
            // confirmation intent and the abandon are device-only and stay here.
            val sink = object : SessionSink {
                override fun write(apk: File) {
                    apk.inputStream().use { input ->
                        session.openWrite("9router.apk", 0, apk.length()).use { output ->
                            input.copyTo(output)
                        }
                    }
                }

                override fun commit() {
                    // The intent the system shows its confirmation from. Without
                    // it the install completes silently on some builds and not at
                    // all on others.
                    session.commit(
                        PendingIntent.getActivity(
                            context,
                            0,
                            Intent(context, AppHostActivity::class.java),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        ).intentSender,
                    )
                }

                override fun abandon() = installer.abandonSession(sessionId)
            }
            commitOrAbandon(sink, apk)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun fetchReleases(): List<Release> {
        val releases = mutableListOf<Release>()
        var url: String? = releasesUrl
        // The feed pages: a channel whose twenty newest releases all lack an
        // APK still carries installable ones behind rel=next. GitHub ends the
        // chain at its last page; the cap only bounds a peer that loops the
        // header back at itself.
        repeat(MAX_FEED_PAGES) {
            val current = url ?: return releases
            val request = Request.Builder()
                .url(current)
                .header("Accept", "application/vnd.github+json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) error("releases feed HTTP ${response.code}")
                val body = response.body?.string() ?: error("empty releases body")
                releases += parseReleases(body)
                url = nextPageUrl(response.header("Link"))
            }
        }
        return releases
    }

    /**
     * The feed's next page, taken from the `Link` response header's
     * `rel="next"` entry, or null when the page just read was the last.
     */
    internal fun nextPageUrl(link: String?): String? {
        if (link == null) return null
        for (part in link.split(',')) {
            if (!part.contains("rel=\"next\"")) continue
            return NEXT_PAGE_URL.find(part)?.groupValues?.get(1)
        }
        return null
    }

    companion object {
        private const val TAG = "InAppUpdater"

        /** The repository whose releases carry the APK. */
        const val REPO = "9router-go/android"

        /** The release feed [InAppUpdater.check] reads by default. */
        internal const val DEFAULT_RELEASES_URL =
            "https://api.github.com/repos/$REPO/releases?per_page=20"

        /** Page-fetch bound for [fetchReleases]; GitHub's real feed ends well inside it. */
        internal const val MAX_FEED_PAGES = 10

        /** The `rel="next"` entry of the feed's `Link` header. */
        private val NEXT_PAGE_URL = Regex("""<([^>]+)>;\s*rel="next"""")

        /**
         * The deadline for one whole update call, read included.
         *
         * The read timeout bounds a single silent read, not the read as a
         * whole: a peer that answers with headers and then trickles the body
         * one byte at a time resets it on every byte and holds the caller —
         * the update-check button's disabled state with it — for as long as it
         * chooses. This is the deadline [check] cannot run past, whatever the
         * connection does in between.
         */
        internal const val CALL_TIMEOUT_SECONDS = 30L

        /**
         * What a channel whose releases carry no APK has to offer this install.
         *
         * [binaryOnly] is the newest apkless release on [channel] that ships a
         * gateway binary for any ABI, or null when none did. The decision is
         * made on the comparison against the staged gateway's tag ([staged])
         * when one exists and [current] otherwise, rather than on the presence
         * of a binary, because the two answers are opposite instructions to an
         * operator: a release that is not newer than what is already running is
         * [UpdateCheck.UpToDate], while one with no binary for [arch] is a
         * release-pipeline gap they can only wait out.
         *
         * [current] and [staged] name two different packages — the APK and the
         * gateway binary — so the UpToDate answer carries [current] and keeps
         * [staged] in its own field.
         */
        internal fun resolveBinaryOnly(
            channel: String,
            binaryOnly: Release?,
            newestOnChannel: String,
            current: String,
            staged: String?,
            arch: String,
        ): UpdateCheck {
            val running = staged ?: current
            return when (binaryOnly) {
                // Nothing on this channel carries a gateway binary either, so the
                // channel has nothing for this install at all.
                null -> UpdateCheck.NoApkOnThisChannel(
                    channel = channel,
                    newestOnChannel = newestOnChannel,
                )
                // The install is already running what the channel published. Reading
                // this as a channel gap - which it used to - told an operator the
                // release pipeline was broken on a gateway that was up to date.
                else -> if (!isNewer(binaryOnly.tagName, running)) {
                    UpdateCheck.UpToDate(current, staged)
                } else {
                    // A newer release, so the question is whether it carries a binary
                    // this device's ABI can run. No such binary is the one genuine
                    // gap: the release shipped one, just not for here.
                    binaryOnly.gatewayBinaryAsset(arch)?.let { asset ->
                        UpdateCheck.BinaryOnly(
                            version = binaryOnly.tagName,
                            downloadUrl = asset.url,
                            sizeBytes = asset.size,
                        )
                    } ?: UpdateCheck.NoApkOnThisChannel(
                        channel = channel,
                        newestOnChannel = binaryOnly.tagName,
                        gatewayOnly = binaryOnly.tagName,
                    )
                }
            }
        }

        /**
         * True when [candidate] is strictly newer than [current].
         *
         * See [compare] for the ordering. This exists as the boolean form
         * because most callers only ask that question.
         */
        fun isNewer(candidate: String, current: String): Boolean =
            compare(candidate, current) > 0

        /**
         * Orders two version strings: negative, zero, positive as [a] is older
         * than, equal to, or newer than [b].
         *
         * The base is a dotted numeric compare, not a string compare: `1.9.10`
         * is newer than `1.9.9`, and a lexicographic comparison gets that
         * backwards. Everything after the first `-` is a prerelease identifier
         * ordered the way semver orders it:
         *
         * - a version with no identifier (`1.9.15`) is newer than the same base
         *   with one (`1.9.15-exp.16`), because the stable build is the one
         *   published after it;
         * - two identifiers are compared part by part, and numeric parts compare
         *   numerically — `exp.13` is newer than `exp.9`, which a plain string
         *   compare reverses.
         *
         * That second rule is what makes an experimental build updatable at all.
         * The previous implementation stripped the suffix before comparing, so
         * every `-exp.N` on one base compared equal and an operator on the
         * experimental channel was told they were up to date no matter how many
         * builds shipped.
         */
        fun compare(a: String, b: String): Int {
            val (baseA, preA) = splitVersion(a)
            val (baseB, preB) = splitVersion(b)

            val partsA = baseA.split(".")
            val partsB = baseB.split(".")
            for (i in 0 until maxOf(partsA.size, partsB.size)) {
                val na = partsA.getOrNull(i)?.toIntOrNull() ?: 0
                val nb = partsB.getOrNull(i)?.toIntOrNull() ?: 0
                if (na != nb) return if (na > nb) 1 else -1
            }

            if (preA.isEmpty() && preB.isEmpty()) return 0
            if (preA.isEmpty()) return 1
            if (preB.isEmpty()) return -1

            val tokensA = preA.split('.', '-')
            val tokensB = preB.split('.', '-')
            for (i in 0 until maxOf(tokensA.size, tokensB.size)) {
                val ta = tokensA.getOrNull(i)
                val tb = tokensB.getOrNull(i)
                // A shorter identifier that matches up to its end has lower
                // precedence: `exp` < `exp.1`.
                if (ta == null) return -1
                if (tb == null) return 1
                val numA = ta.toIntOrNull()
                val numB = tb.toIntOrNull()
                val order = when {
                    numA != null && numB != null -> numA.compareTo(numB)
                    // Numeric identifiers have lower precedence than
                    // alphanumeric ones, per semver.
                    numA != null -> -1
                    numB != null -> 1
                    else -> ta.compareTo(tb)
                }
                if (order != 0) return if (order > 0) 1 else -1
            }
            return 0
        }

        private fun splitVersion(version: String): Pair<String, String> {
            val trimmed = version.trim().removePrefix("v").removePrefix("V")
            val dash = trimmed.indexOf('-')
            return if (dash < 0) {
                trimmed to ""
            } else {
                trimmed.substring(0, dash) to trimmed.substring(dash + 1)
            }
        }
    }
}

/** What [InAppUpdater.check] found. */
sealed class UpdateCheck {
    data class Available(
        val version: String,
        val notes: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256: String?,
        /**
         * Why the checksum is absent when it is: the fetch's failure, or null
         * when the release simply publishes no digest.
         *
         * The refusal the operator eventually gets has to name which of the
         * two happened, or a network failure reads as a release-pipeline
         * defect. Null when [sha256] is present.
         */
        val checksumFailure: String? = null,
    ) : UpdateCheck()

    /**
     * The install is current on its channel.
     *
     * [current] is the app package's own version - the value the caller passed
     * to [InAppUpdater.check]. It is never the staged gateway's tag: after a
     * binary-only update the two disagree, and naming the gateway tag here
     * read as the app's version to the operator looking at the Settings row
     * while the installed APK was the older one.
     *
     * [stagedBinary] is the staged gateway binary's tag, when one exists. It
     * travels apart from [current] because it names a different package: the
     * gateway binary the next start runs, not this APK.
     */
    data class UpToDate(
        val current: String,
        val stagedBinary: String? = null,
    ) : UpdateCheck()

    /**
     * A newer gateway binary exists, and the release carries no APK.
     *
     * The one update an APK can take without installing a new APK: the binary
     * is copied into the app's own storage and the next start runs it (see
     * [GatewayBinaryStage]). There is no system confirmation step, which is why
     * this is *not* folded into [Available] - one shows a package-installer
     * prompt, the other replaces a file and needs the gateway restarted.
     *
     * [sizeBytes] is what the release feed reported; it may be 0 when the feed
     * omitted it, and a caller must not hang a progress claim on it.
     */
    data class BinaryOnly(
        val version: String,
        val downloadUrl: String,
        val sizeBytes: Long,
    ) : UpdateCheck()
    /**
     * The channel has releases, and none of them carries an APK this device can
     * take.
     *
     * Reported apart from [UpToDate] because the two mean opposite things to an
     * operator: up to date is a result they can act on by doing nothing, while
     * this one is a gap in the release pipeline that no setting of theirs can
     * close. Returning "up to date" here would tell them to stop looking, on the
     * one channel where looking is the only way to find out.
     */
    data class NoApkOnThisChannel(
        val channel: String,
        val newestOnChannel: String,
        /**
         * The newest release on this channel that ships a gateway binary, when
         * there is one.
         *
         * The app cannot be replaced, but the binary can, so this is not the
         * dead end the message used to describe. Null means the channel really
         * has nothing for this install.
         */
        val gatewayOnly: String? = null,
    ) : UpdateCheck()
    data class Failed(val reason: String) : UpdateCheck()
}

/** One release from the feed, with the parts this app needs. */
internal data class Release(
    val tagName: String,
    val body: String?,
    val androidAsset: Asset?,
    /** Every asset in the release, so a caller can find one by its own rule. */
    val assets: List<Asset> = emptyList(),
    /** The raw text of the release's `SHA256SUMS.txt`, when it has one. */
    val checksumsBody: String? = null,
) {
    data class Asset(val name: String, val url: String, val size: Long)
    /**
     * The gateway binary asset for [arch], when this release carries one.
     *
     * `make cross` names these `9router-go-android-arm64` and
     * `9router-go-android-amd64`. The match is on the exact asset name rather
     * than a prefix, because the APK upload shares the `9router-go-android`
     * stem: a prefix match with a naive `.apk` exclusion still resolves the
     * wrong file the day an asset is named `9router-go-android-arm64.apk.sha`.
     *
     * The release pipeline uploads `9router-go-android-arm64` from `make cross`
     * (see `.github/workflows/release.yml`). Before that upload existed, no
     * release had ever carried it, which is why the in-place updater always
     * reported "no Android gateway binary" — the asset was built locally for
     * the APK and never published.
     */
    fun gatewayBinaryAsset(arch: String): Asset? =
        assets.firstOrNull { it.name == "9router-go-android-$arch" }

    /**
     * The first gateway binary this release carries for any ABI, when it has
     * one.
     *
     * Used only to answer "does this release have a binary-only update", so the
     * ABI does not matter: a caller that is going to install one asks
     * [gatewayBinaryAsset] with the device's own arch.
     */
    fun gatewayBinaryAsset(): Asset? =
        ARCHS.firstNotNullOfOrNull { gatewayBinaryAsset(it) }

    companion object {
        /** Every ABI `make cross` (and so the release pipeline) publishes. */
        val ARCHS = listOf("arm64", "amd64")
    }

    /**
     * The digest published for this asset, if the release carries one.
     *
     * `SHA256SUMS.txt` lists every asset's digest as `<hex>  <name>`. The lookup
     * is by exact asset name, and an absent entry yields null — which the
     * installer then refuses, rather than installing something unverified.
     */
    fun sha256For(assetName: String): String? =
        checksumsBody?.let { parseChecksums(it)[assetName] }
}

/**
 * The version this install is running, as an update check must see it.
 *
 * The staged binary when one exists, else the bundled one [currentVersion]
 * stands for. A check that compared only the bundled version would keep offering
 * an update whose binary has already replaced it — the same "up to date" a
 * fresh install reports, over a gateway running something the feed released
 * afterwards.
 */
internal fun stagedOrBundledVersion(context: Context, currentVersion: String): String =
    GatewayBinaryStage.stagedVersion(context) ?: currentVersion

/**
 * The calls an install makes into an open [PackageInstaller.Session], behind an
 * interface: the write, the commit, and the abandon a failed write owes.
 *
 * The seam exists for [commitOrAbandon]. Which of commit and abandon ends a
 * session is a decision a JVM can make; opening a real session, writing the
 * APK and showing the confirmation are device-only, so they stay in
 * [InAppUpdater.installApk] with the caller that owns them.
 */
internal interface SessionSink {
    /** Copies [apk] into the open session. */
    fun write(apk: File)

    /** Commits the session with the confirmation intent the system shows. */
    fun commit()

    /**
     * Releases the APK bytes the session holds. Only reachable after a failed
     * [write] or [commit]; its own failure must not replace theirs.
     */
    fun abandon()
}

/**
 * Writes the APK into an install session, abandoning the session when either
 * step throws.
 *
 * A commit or an abandon is what ends a session. An exception in between
 * leaves neither, and PackageInstaller keeps the APK bytes until the process
 * dies — so one failed write turns every later update attempt into a failure,
 * with no message that names the session. The abandon is therefore mandatory
 * on the failure path, and its own failure is suppressed rather than
 * rethrown: the caller's error is the one that explains what happened, and
 * losing it to a second exception during cleanup hides the real bug.
 */
internal fun commitOrAbandon(sink: SessionSink, apk: File) {
    try {
        sink.write(apk)
        sink.commit()
    } catch (failure: Throwable) {
        try {
            sink.abandon()
        } catch (abandonFailure: Throwable) {
            failure.addSuppressed(abandonFailure)
        }
        throw failure
    }
}

/**
 * Reads a `SHA256SUMS.txt` body into name → digest pairs.
 *
 * One parser for every install path, because they differ only in how they learn
 * the asset's name: the APK path holds a release `Asset`, the binary-only path
 * holds a URL. Format is `<hex>  <name>`, with an optional `*` prefix on
 * binary-mode entries.
 */
internal fun parseChecksums(body: String): Map<String, String> =
    body.lineSequence()
        .mapNotNull { line ->
            // Compiled once, not per line: a check that reads a whole
            // SHA256SUMS.txt paid a Pattern per entry.
            val parts = line.trim().split(CHECKSUM_LINE_SPLIT, limit = 2)
            if (parts.size != 2) null else parts[1].removePrefix("*") to parts[0]
        }
        .toMap()

/** One whitespace pattern for the whole file. */
private val CHECKSUM_LINE_SPLIT = Regex("\\s+")

/**
 * The digest the release publishes for the asset whose download URL is
 * [downloadUrl], or null when the release publishes none - which the
 * binary-only path refuses rather than stages unverified.
 *
 * The release feed gives a URL, not an asset record, so the lookup takes the
 * name out of that URL - the same name SHA256SUMS.txt keys on. A name the
 * checksums body does not carry resolves to null, and the caller's refusal
 * is loud: the stage never happens.
 */
internal fun publishedDigestFor(checksumsBody: String?, downloadUrl: String): String? =
    checksumsBody?.let { parseChecksums(it)[downloadUrl.substringAfterLast('/')] }

/**
 * Parses the GitHub Releases JSON into [Release] objects.
 *
 * The feed is a JSON array, so it is parsed as one. The previous implementation
 * sliced the text on `"tag_name"` markers and read every field by regex, which
 * made a release body the parser's own delimiter: a changelog that quotes the
 * field name — this project's own changelog can — started a phantom release
 * whose "first asset" belonged to a different one, and a body carrying a nested
 * release object or a markdown table of brackets confused the asset scan too.
 * Typed accessors read every escape GitHub applies exactly once.
 *
 * A malformed feed now throws instead of yielding a best-effort list: a
 * salvaged list names a release the feed never published, while the exception
 * maps to `UpdateCheck.Failed` in [check]'s caller, which the UI already
 * renders.
 *
 * `checksumsBody` is left null here. The digest file is a *separate* download —
 * the release feed carries its URL, not its contents — so it is fetched lazily
 * by the caller only when an update is actually being installed.
 */
internal fun parseReleases(json: String): List<Release> =
    JSONArray(json).let { feed ->
        (0 until feed.length()).mapNotNull { i -> feed.optJSONObject(i)?.toRelease() }
    }

/**
 * One feed entry as a [Release], or null when it is not a release this app can
 * order or offer.
 *
 * A non-object entry, and one whose `tag_name` is missing, carry neither a
 * version to compare nor an asset to install, so both are skipped — the same
 * skip the previous regex parser made when no tag could be read.
 */
private fun JSONObject.toRelease(): Release? {
    val tagName = optString("tag_name")
    if (tagName.isEmpty()) return null
    val assets = optJSONArray("assets")
        ?.let { array ->
            (0 until array.length()).mapNotNull { i ->
                array.optJSONObject(i)?.let { asset ->
                    val name = asset.optString("name")
                    val url = asset.optString("browser_download_url")
                    // Without a name the asset cannot be matched, and without
                    // a URL it cannot be downloaded, so it is not an asset
                    // this app can act on either way.
                    if (name.isEmpty() || url.isEmpty()) null
                    else Release.Asset(name, url, asset.optLong("size"))
                }
            }
        }
        ?: emptyList()
    return Release(
        tagName = tagName,
        // A missing `body`, and an explicit null, both mean "no notes": the
        // second is what the API sends for a release published without one.
        body = if (has("body") && !isNull("body")) optString("body") else null,
        // The APK's asset name is `9router-go.apk`, shared by both channels,
        // so "android" no longer appears in it. The `.apk` suffix alone is the
        // identifier: the gateway binaries the release also carries are named
        // `9router-go-android-<arch>` with no extension, and a digest file
        // would be `...apk.sha`, which this also excludes.
        androidAsset = assets.firstOrNull {
            it.name.endsWith(".apk", ignoreCase = true)
        },
        assets = assets,
    )
}
