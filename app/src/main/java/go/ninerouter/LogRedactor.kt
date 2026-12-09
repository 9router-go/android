package go.ninerouter.app

/**
 * Removes credentials from a log line before it leaves the app.
 *
 * The gateway logs the request URL on a keep-alive retry, and some providers put
 * a live key in the query string — Vertex passes the API key as `?key=`, and
 * several OpenAI-compatible gateways accept `?api_key=`. A log shared from the
 * phone therefore carries a working credential into whatever chat app or mail
 * client the operator picked. The log itself keeps the line: it is the operator's
 * own device and the URL is what makes the line useful. Only the copy that leaves
 * the app is redacted.
 *
 * The patterns are deliberately narrow. A log is read to diagnose a request, so
 * over-redacting turns the report into noise; these match the parameter names
 * that actually carry a secret and leave the rest of the URL intact.
 *
 * Three shapes matter in practice, because the gateway logs all three: a query
 * parameter in the request URL it logs on retry (`?refresh_token=…`), a header
 * in a logged header dump (`x-goog-api-key: …`), and a JSON field in a logged
 * request body (`"client_secret": "…"`).
 */
object LogRedactor {
    /**
     * Query parameters, header names and JSON fields whose value is a
     * credential.
     *
     * Matched case-insensitively as `name=value` (query string, form body),
     * `name: value` (logged header dump) or `"name": value` (logged JSON
     * body), up to the next `&`, quote, whitespace or end of line, so a value
     * is replaced without eating the rest of the line. The spellings follow
     * the gateway's own detector list, which carries each name with and
     * without `-`/`_` separators.
     */
    private val SECRET_PARAMS = listOf(
        "key",
        "api_key",
        "apikey",
        "api-key",
        "access_key",
        "access-key",
        "accesskey",
        "access_token",
        "access-token",
        "accesstoken",
        "auth_token",
        "auth-token",
        "authtoken",
        "client_secret",
        "client-secret",
        "clientsecret",
        "private_token",
        "private-token",
        "privatetoken",
        "refresh_token",
        "refresh-token",
        "refreshtoken",
        // `secret_key` is the gateway's own spelling of the same label
        // (`labelledSecretRe`, internal/guardrails/detectors.go), and the
        // gateway logs the request URL that carries it. Neither `secret`
        // (the mandatory [:=] follows it only in `secret=`, never in
        // `secret_key=`) nor `key` (no \b inside the longer word) reaches
        // the value, so the credential survived a shared log.
        "secret_key",
        "secretkey",
        "password",
        "passwd",
        "secret",
        "sig",
        "signature",
        "token",
    )

    private val PARAM_PATTERN = Regex(
        "(?i)\\b(" + SECRET_PARAMS.joinToString("|") { Regex.escape(it) } +
            ")([\"']?\\s*[:=]\\s*[\"']?)([^&\\s\"']+)",
    )

    /** `Authorization: Bearer …` and friends, in a logged header dump. */
    private val AUTH_HEADER = Regex("(?i)\\b(bearer\\s+)[A-Za-z0-9._\\-+/=]{8,}")

    /** A provider key that appears bare, e.g. `AIza…` or `sk-…`. */
    private val BARE_KEY = Regex("\\b(sk-[A-Za-z0-9_\\-]{16,}|AIza[A-Za-z0-9_\\-]{20,})")

    /** The same line with every credential replaced by `REDACTED`. */
    fun redact(line: String): String {
        var out = PARAM_PATTERN.replace(line) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}REDACTED"
        }
        out = AUTH_HEADER.replace(out) { m -> "${m.groupValues[1]}REDACTED" }
        out = BARE_KEY.replace(out, "REDACTED")
        return out
    }

    /** Every line redacted, in order. */
    fun redact(lines: List<String>): List<String> = lines.map(::redact)
}
