package go.ninerouter.app

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * The machine's dashboard CLI token, derived exactly the way the gateway
 * derives it.
 *
 * The gateway's login gate accepts three credentials: a session cookie, an API
 * key, or this CLI token. The cookie is the one the WebView dashboard uses, and
 * it is `httpOnly` - the app cannot read it, and a native screen therefore has
 * no way to present it. The API key authenticates as a *client* of the gateway,
 * which is a different thing from being its operator, and most dashboard routes
 * refuse it.
 *
 * The CLI token is the credential that fits. It is not a password: it is
 * `sha256(machineId + "9r-cli-auth" + cliSecret).hex[:16]`, derived from two
 * files the app itself creates under DATA_DIR before the gateway boots
 * ([GatewayService.ensureTokenFiles]). Deriving it here rather than reading it
 * off a login means:
 *
 *  - the operator logs into the WebView dashboard once, for the dashboard;
 *  - every native screen talks to the same API with the same authority, with no
 *    second credential to keep in sync and no cookie to smuggle;
 *  - a token is useless off this device, because it is derived from files that
 *    only exist in this app's private storage.
 *
 * The formula is mirrored from `internal/auth/clitoken.go` - including the salt
 * and the 16-character truncation, which is what the gateway compares against.
 *
 * The token is derived once per *generation* of the two files. Deriving it is
 * two file reads and a SHA-256, and that was being paid on every request -
 * including the 1 Hz status poll. [token] is therefore memoized on the data
 * directory plus both files' `lastModified` and `length`, so a repeated call
 * with unchanged files costs four stats and a map lookup; a rotated secret or
 * a different data dir changes the key and re-derives.
 */
class CliToken(private val context: Context) {
    /**
     * The token, or an empty string when the two files it is derived from are
     * missing.
     *
     * Empty means the gateway has not booted far enough to have its files read,
     * which is a state the caller has to be able to represent - a screen that
     * rendered "unauthorized" on a gateway that is still starting would be
     * blaming the operator for a race. The directory itself always resolves -
     * to the app-private fallback before the operator has picked one, and to
     * the chosen entry's own folder even when that folder cannot be created -
     * so an empty result is only ever a missing credential file and never a
     * missing configuration.
     */
    fun token(): String = token(DataDirStore(context).effectiveDir(context))

    /**
     * The token for one specific data directory.
     *
     * The gateway derives its token from its own `DATA_DIR` (see
     * `internal/auth/clitoken.go`), so a second instance holds a *different*
     * token: this app runs one gateway per instance, each with its own
     * directory. A client bound to a secondary instance that read the
     * operator's global folder presented primary's credential to gw2's login
     * gate and was refused - which surfaced as "the gateway did not return a
     * key" rather than as a credential mismatch, because the 401 is reported
     * up as an empty create response.
     */
    fun token(dataDir: File): String {
        val (machineIdFile, cliSecretFile) = tokenFiles(dataDir)
        // Stat, do not read: `lastModified` and `length` are answered from the
        // directory entry, so a warm call costs four stats and a map lookup
        // instead of two file reads and a SHA-256 - which is what the 1 Hz
        // status poll was paying on every request.
        val key = cliTokenCacheKey(dataDir)
        // getOrPut, not computeIfAbsent: the read and the digest run outside
        // any lock, and a thread racing a cold key derives the same value and
        // overwrites it with an identical one.
        return CACHE.getOrPut(key) {
            CliTokenDerive.tokenFrom(
                machineId = readHex(machineIdFile),
                cliSecret = readHex(cliSecretFile),
            )
        }
    }

    /**
     * Drops this data directory's cached tokens, so the next call re-derives.
     *
     * A 401 is the gateway saying the token this app just presented is not the
     * one it derives now. The rotation that does it usually moves a stamp or
     * a size and the key moves with it, but a same-length rewrite that lands
     * inside one mtime tick moves nothing [cliTokenCacheKey] reads, and the
     * rejection itself is the only signal left. The caller drops the entry on
     * seeing [ApiClient.Result.Unauthorized] rather than re-presenting a
     * credential the gateway has already refused.
     */
    fun invalidate(dataDir: File) {
        CACHE.keys.removeAll { it.startsWith(dataDir.absolutePath + KEY_FIELD_SEPARATOR) }
    }

    private fun readHex(file: File): String =
        try {
            if (!file.isFile) "" else file.readText().trim()
        } catch (_: Exception) {
            ""
        }

    private companion object {
        /**
         * Derived tokens, keyed by [cliTokenCacheKey].
         *
         * Lives at type level because [CliToken] is constructed per request
         * (`CliToken(appContext).token(dataDir)` in `ApiClient.applyAuth`): a
         * cache on the instance would never be warm. The key carries the data
         * directory and both files' stamps and lengths, so every client -
         * primary or a second instance's - gets its own entry and none of them
         * can serve another directory's credential. Built unconditionally; the
         * map is only ever a handful of entries, one per data directory
         * generation.
         */
        val CACHE: MutableMap<String, String> = ConcurrentHashMap()
    }
}

/**
 * The two files a token generation is read from, in key order.
 *
 * One naming point for the key and the derivation: a key over one pair and a
 * read of another is a cache that never invalidates.
 */
private fun tokenFiles(dataDir: File): Pair<File, File> = Pair(
    File(dataDir, "machine-id"),
    File(dataDir, File("auth", "cli-secret").path),
)

/**
 * Separates the fields of [cliTokenCacheKey].
 *
 * NUL rather than anything printable: the key concatenates a data directory
 * path with numbers, and a path can contain every character a filesystem
 * allows.
 */
private const val KEY_FIELD_SEPARATOR = "\u0000"

/**
 * The cache key for a derived CLI token: the data directory plus the
 * `lastModified` and `length` of the two files the token is derived from, in
 * the order `machine-id`, `auth/cli-secret`.
 *
 * Pure function of the data directory - it stats, never reads - so the
 * invalidation can be tested without a `Context`: a key that does not move when
 * a file does is the failure this exists to prevent - it serves a credential
 * the gateway has already rotated away, and every native screen answers 401
 * reading as "the app is not logged in".
 *
 * `length` is half the key because `lastModified` alone is not enough: a volume
 * with coarse mtime granularity (FAT32 stamps two seconds) hands a rewritten
 * file the stamp its predecessor had, and a clock-only key keeps serving the
 * pre-rotation token until the clock moves. A rewrite that lands in the same
 * tick *and* keeps the same length is still invisible - catching that needs the
 * content, which costs the two file reads the cache exists to avoid.
 */
internal fun cliTokenCacheKey(dataDir: File): String =
    dataDir.absolutePath +
        tokenFiles(dataDir).toList()
            .joinToString("") { KEY_FIELD_SEPARATOR + it.lastModified() + KEY_FIELD_SEPARATOR + it.length() }

/**
 * The CLI token derivation, as a pure function.
 *
 * Split out of [CliToken.token] because the formula is the whole point: if the
 * salt, the order or the truncation drifts from the gateway's, every native
 * screen answers 401 and the failure looks like a login problem rather than an
 * arithmetic one. A pure function can be pinned against a vector the gateway
 * itself produces; a method that needs a `Context` can only be pinned against
 * itself.
 *
 * Mirrors `internal/auth/clitoken.go`, including the salt and the truncation,
 * which are the two details the gateway's comparison actually depends on.
 */
internal object CliTokenDerive {
    fun tokenFrom(machineId: String, cliSecret: String): String {
        if (machineId.isEmpty() || cliSecret.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((machineId + "9r-cli-auth" + cliSecret).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.substring(0, 16)
    }
}
