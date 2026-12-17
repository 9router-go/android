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
     *
     * The separator in PARAM_PATTERN also admits the escape character the
     * gateway json logger writes in front of a quote (LOG_FORMAT=json,
     * internal/log/log.go output() marshals the whole entry), so a body
     * the gateway logs as a string - the body and preview values in
     * handlers/chat/antigravity_quota_refresh.go and proxy/gemini.go -
     * still reaches the label match on its wire text.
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
        "private_key",
        "privatekey",
        "private-key",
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

    /**
     * A PEM private-key block, masked whole.
     *
     * The gateway logs request bodies, and a Vertex service-account key or
     * an operator-generated key lands there verbatim. The label match alone
     * is not enough: its value class stops at the whitespace inside the PEM
     * header, so the base64 body - the credential - survives. The body class
     * terminates at the `-----END` delimiter and admits `-`, so a match
     * cannot bridge a repeated BEGIN header. The label class is `*`, not the
     * gateway's `+`, because OpenSSL's default PKCS#8 form is the bare
     * `PRIVATE KEY`.
     *
     * The body class also admits the backslash, which a raw multi-line block
     * never carries: a log line is one physical line, and Go's JSON marshaller
     * (LOG_FORMAT=json) escapes every newline inside a string as the two
     * characters backslash + `n`. Without the backslash in the class the match
     * stops at the first escape, the label match then stops at the space
     * inside the BEGIN header, and the base64 body survives on the line the
     * operator shares. The gateway's own detector never sees this shape - it
     * walks decoded JSON strings; the redactor walks the wire text.
     */
    private val PEM_KEY = Regex(
        "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[A-Za-z0-9+/=\\s:,-\\\\]+-----END [A-Z0-9 ]*PRIVATE KEY-----",
    )

    /**
     * The optional escape character before each quote is what a JSON
     * marshaller writes in front of a quote. Without it the separator
     * group cannot match an escaped quote, so a labelled credential
     * inside a logged JSON body survives the export or the share.
     */
    private val PARAM_PATTERN = Regex(
        "(?i)\\b(" + SECRET_PARAMS.joinToString("|") { Regex.escape(it) } +
            ")(\\\\?[\"']?\\s*[:=]\\s*\\\\?[\"']?)([^&\\s\"']+)",
    )

    /**
     * A quoted separator must mask to its closing quote (or end of line,
     * for the truncated record a json logger cuts at the entry boundary):
     * a passphrase holds spaces, and the single-word value class above
     * left the credential's tail in the exported and shared log. The
     * separator's trailing quote is required here - without it the class
     * would swallow the rest of an unquoted line. `\\.` keeps an escaped
     * quote inside the value, and the lookahead leaves the closing quote
     * in the line so the shape the operator reads is preserved.
     */
    private val QUOTED_PARAM_PATTERN = Regex(
        "(?i)\\b(" + SECRET_PARAMS.joinToString("|") { Regex.escape(it) } +
            ")(\\\\?[\"']?\\s*[:=]\\s*\\\\?[\"'])((?:\\\\.|[^\"\\\\])*)(?=\"|$)",
    )

    /**
     * `Authorization: Basic ***` and friends, in a logged header dump.
     *
     * The scheme is not always `bearer`: a provider answers with Basic
     * base64, Digest or a bare token, and the label is not always plain
     * `Authorization` either - a proxy request carries
     * `Proxy-Authorization` and a gateway-side hop carries
     * `X-Auth-Token`. Both shapes left the whole credential in the
     * exported and shared log, so the label - not the scheme word -
     * anchors the match and the pattern covers every label the header
     * dump uses. The label sits after a `\b`, which `authorization_code`
     * does not have, so a JSON field that merely starts with the word
     * is not matched.
     *
     * The value class is the gateway's own `bearerTokenRe`
     * (internal/guardrails/detectors.go:183), so `~` is admitted: a token
     * carrying one had its head replaced and its tail written to the
     * shared log verbatim.
     *
     * The class also admits the escapes the gateway's json logger writes
     * inside a logged string (LOG_FORMAT=json, internal/log/log.go
     * output() marshals the whole entry, so a newline is the two
     * characters backslash + `n`). The redactor walks that wire text, not
     * the decoded string - the same reason PEM_KEY's body class and
     * PARAM_PATTERN's separator admit the backslash - so a bearer value an
     * escape broke in two is one credential and only the whole of it is
     * masked; without the escape in the class the match stopped at it and
     * the tail survived. The escaped quote that ends the value stays out
     * of the class on purpose: the mask stops before it, so an exported
     * record keeps its JSON shape instead of swallowing the closing
     * delimiter.
     */
    private val AUTH_HEADER = Regex(
        "(?i)\\b(authorization|proxy-authorization|x-auth-token)" +
            "(\\\\?[\"']?\\s*[:=]\\s*\\\\?[\"']?)" +
            "([A-Za-z0-9._-]+\\s+)?" +
            "(?:[A-Za-z0-9._~+/=-]|\\\\[ntr]){8,}"
    )

    /**
     * A provider key that appears bare, e.g. `AIza…` or `sk-…`.
     *
     * The shapes are the gateway's own `apiKeyDetectors` list
     * (internal/guardrails/detectors.go:164-176): sk-, AIza, hf_, ghp/gho/
     * ghu/ghs/ghr_ and github_pat_, xoxb/a/p/r-, and AKIA/ASIA + 16. Each
     * carries the gateway's own length floor, so short lookalikes survive.
     * Case-sensitive on purpose: the gateway's regexes are too, and the
     * prefixes are uppercase in the wild.
     */
    private val BARE_KEY = Regex(
        "\\b(sk-[A-Za-z0-9_\\-]{16,}|AIza[A-Za-z0-9_\\-]{20,}|hf_[A-Za-z0-9]{34,}|" +
            "gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{22,}|" +
            "xox[bapr]-[A-Za-z0-9\\-]{10,}|A[KS]IA[0-9A-Z]{16})",
    )

    /** The same line with every credential replaced by `REDACTED`. */
    fun redact(line: String): String {
        // PEM first: the label match below would eat the BEGIN delimiter and
        // leave the base64 body behind.
        var out = PEM_KEY.replace(line, "REDACTED")
        out = QUOTED_PARAM_PATTERN.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}REDACTED"
        }
        out = PARAM_PATTERN.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}REDACTED"
        }
        out = AUTH_HEADER.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}REDACTED"
        }
        out = BARE_KEY.replace(out, "REDACTED")
        return out
    }

    /** Every line redacted, in order. */
    fun redact(lines: List<String>): List<String> = lines.map(::redact)
}
