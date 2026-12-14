package go.ninerouter.app

import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Asks the gateway to drain and exit, the same way the CLI and the dashboard
 * do it.
 *
 * The endpoint is `POST /api/version/shutdown` with the machine's own CLI
 * token, and the token is derived from two files the gateway itself writes on
 * first boot:
 *
 *     sha256(machineId + "9r-cli-auth" + cliSecret).hex[:16]
 *
 * Deriving it here instead of reading a config value means the app needs no
 * extra credential plumbing: the token exists because the data directory
 * exists, which it does by the time a stop is ever requested.
 *
 * This is the portable stop path. Android's `java.lang.Process` exposes no
 * `pid()` for a child, so `Os.kill` cannot be aimed at it, and `destroy()`
 * sends SIGKILL, which cuts a SQLite write mid-transaction. The endpoint lets
 * the server drain its listener and its streams first, which is what the CLI
 * relies on for the same reason.
 */
object GatewayStop {
    private const val TAG = "GatewayStop"
    private const val SHUTDOWN_PATH = "/api/version/shutdown"

    /** The connect budget for the shutdown request. */
    internal const val CONNECT_TIMEOUT_MS = 3_000

    /** The read budget: the gateway drains its listener and streams first. */
    internal const val READ_TIMEOUT_MS = 5_000

    /**
     * The caller's budget for the whole request.
     *
     * Strictly larger than the two timeouts' sum, deliberately: when this
     * equalled `connect + read`, the outer wait expired at the same instant
     * the socket read was going to time out. The future was never cancelled
     * and the caller always took the `TimeoutException` branch, so it
     * `destroy()`ed - SIGKILL - a gateway that was mid-drain, which is the
     * cut of a SQLite write this class exists to prevent.
     */
    internal const val STOP_BUDGET_MS = CONNECT_TIMEOUT_MS + READ_TIMEOUT_MS + 2_000L

    /**
     * Returns true when the gateway acknowledged the stop request.
     *
     * A false result is not an error the caller must distinguish: the caller
     * falls back to `destroy()` either way, and a gateway that did not answer
     * in time is a gateway that is not draining.
     */
    fun request(dataDir: File, host: String, port: Int): Boolean =
        request(dataDir, host, port, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)

    /**
     * Asks the gateway to drain and exit, with the two timeouts as parameters.
     *
     * The seam exists so the timeouts can be driven from a test: a
     * `ServerSocket` that accepts and never answers proves the read timeout -
     * not the caller's budget - is what ends a request to a gateway that is
     * not draining.
     */
    internal fun request(
        dataDir: File,
        host: String,
        port: Int,
        connectTimeout: Int,
        readTimeout: Int,
    ): Boolean {
        val token = try {
            deriveToken(dataDir)
        } catch (e: Exception) {
            AppLog.w(TAG, "cannot derive CLI token", e)
            return false
        }
        if (token.isEmpty()) return false

        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://$host:$port$SHUTDOWN_PATH")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                this.connectTimeout = connectTimeout
                this.readTimeout = readTimeout
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("x-9r-cli-token", token)
            }
            conn.outputStream.use { it.write("{}".toByteArray()) }
            val code = conn.responseCode
            AppLog.i(TAG, "shutdown request answered $code")
            code == 200
        } catch (e: Exception) {
            AppLog.w(TAG, "shutdown request failed", e)
            false
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Reads the two hex files and hands them to [CliTokenDerive], the single
     * derivation the native screens use.
     *
     * This used to repeat the formula here: same salt, same `[:16]`
     * truncation, but uncached and through the platform's default charset
     * where the shared one pins UTF-8. Two copies of a credential formula is
     * one drift away from a graceful stop answering 401 — and a 401 sends the
     * caller to `destroy()`, the SIGKILL cut of a SQLite write this class
     * exists to prevent. The gateway's own formula is pinned against vectors
     * in [go.ninerouter.app.CliTokenTest]; a copy of it here could only be
     * pinned against itself.
     *
     * The "read" half stays here because it is this class's own contract: the
     * gateway writes both files during its first boot, and a stop requested
     * before that must derive nothing rather than a token the gateway would
     * refuse. An absent file yields an empty token, never a fabricated one.
     */
    internal fun deriveToken(dataDir: File): String {
        val machineId = readHex(File(dataDir, "machine-id")) ?: return ""
        val secret = readHex(File(dataDir, "auth/cli-secret")) ?: return ""
        return CliTokenDerive.tokenFrom(machineId, secret)
    }

    private fun readHex(file: File): String? {
        if (!file.isFile) return null
        val text = file.readText().trim()
        return text.ifEmpty { null }
    }
}
