package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins every credential shape a gateway log actually carries, and the shapes
 * that must survive untouched.
 *
 * The gateway logs the full request URL on a keep-alive retry, and it logs
 * header dumps and request bodies too. A provider key therefore reaches the
 * log in three shapes — `?refresh_token=…` in the URL, `x-goog-api-key: …` in
 * a header dump, `"client_secret": "…"` in a body — and the redactor only
 * covered the first. Each case below is one shape; the negative cases pin the
 * other half of the contract, because an over-eager redactor turns a
 * diagnostic log into noise just as surely as a leak turns it into an
 * incident.
 */
class LogRedactorTest {

    // --- Query-string shapes: what the gateway logs on retry ---------------

    @Test
    fun `a vertex key in the query string is redacted`() {
        val line = "GET /v1/chat?key=AIzaSyB1234567890abcdef&model=x HTTP/1.1"
        val redacted = LogRedactor.redact(line)

        assertEquals("GET /v1/chat?key=REDACTED&model=x HTTP/1.1", redacted)
        assertTrue("the URL must survive so the report stays useful", redacted.contains("/v1/chat"))
        assertTrue("the param name must survive", redacted.contains("key="))
    }

    @Test
    fun `an openai-style api key in the query string is redacted`() {
        val redacted = LogRedactor.redact("POST /v1/responses?api_key=9f8e7d6c5b4a3210")

        assertEquals("POST /v1/responses?api_key=REDACTED", redacted)
    }

    @Test
    fun `api-key spellings with and without separators are redacted`() {
        assertEquals("?apikey=REDACTED", LogRedactor.redact("?apikey=9f8e7d6c5b4a3210"))
        assertEquals("?api-key=REDACTED", LogRedactor.redact("?api-key=9f8e7d6c5b4a3210"))
        assertEquals("?accesskey=REDACTED", LogRedactor.redact("?accesskey=9f8e7d6c5b4a3210"))
        assertEquals("?access-key=REDACTED", LogRedactor.redact("?access-key=9f8e7d6c5b4a3210"))
    }

    @Test
    fun `an oauth refresh token in the query string is redacted`() {
        val redacted = LogRedactor.redact("GET /oauth/callback?refresh_token=1//0abcdefghij&state=xyz")

        assertEquals("GET /oauth/callback?refresh_token=REDACTED&state=xyz", redacted)
    }

    @Test
    fun `oauth param spellings with and without separators are redacted`() {
        assertEquals("?refresh-token=REDACTED", LogRedactor.redact("?refresh-token=1//0abcdefghij"))
        assertEquals("?refreshtoken=REDACTED", LogRedactor.redact("?refreshtoken=1//0abcdefghij"))
        assertEquals("?access-token=REDACTED", LogRedactor.redact("?access-token=1//0abcdefghij"))
        assertEquals("?accesstoken=REDACTED", LogRedactor.redact("?accesstoken=1//0abcdefghij"))
        assertEquals("?auth_token=REDACTED", LogRedactor.redact("?auth_token=1//0abcdefghij"))
        assertEquals("?private-token=REDACTED", LogRedactor.redact("?private-token=1//0abcdefghij"))
    }

    @Test
    fun `a client secret in the query string is redacted`() {
        val redacted = LogRedactor.redact("GET /token?client_secret=GOCSPX-1234567890abcdef")

        assertEquals("GET /token?client_secret=REDACTED", redacted)
    }

    @Test
    fun `a secret param is matched case-insensitively`() {
        assertEquals("?REFRESH_TOKEN=REDACTED", LogRedactor.redact("?REFRESH_TOKEN=1//0abcdefghij"))
        assertEquals("?Client-Secret=REDACTED", LogRedactor.redact("?Client-Secret=GOCSPX-1234567890abcdef"))
    }

    @Test
    fun `a secret key spelling with separators is redacted`() {
        // `secret_key` is a name the gateway's own secret detector masks
        // (`labelledSecretRe`, internal/guardrails/detectors.go), and the
        // gateway logs the request URL that carries it. Neither `secret`
        // (no [:=] after it) nor `key` (no \b inside the longer word)
        // reaches the value, so the credential survived a shared log.
        assertEquals("?secret_key=REDACTED", LogRedactor.redact("?secret_key=GOCSPX***abc"))
        assertEquals("?secretkey=REDACTED", LogRedactor.redact("?secretkey=GOCSPX***abc"))
    }

    @Test
    fun `a secret key in a json body is redacted`() {
        val line = """{"grant_type":"authorization_code","secret_key":"GOCSPX...cdef"}"""
        val redacted = LogRedactor.redact(line)

        assertEquals("""{"grant_type":"authorization_code","secret_key":"REDACTED"}""", redacted)
    }

    // --- Header shapes: a logged header dump --------------------------------

    @Test
    fun `a google api key header is redacted`() {
        val redacted = LogRedactor.redact("x-goog-api-key: AIzaSyB1234567890abcdef")

        assertEquals("x-goog-api-key: REDACTED", redacted)
        assertFalse(redacted.contains("AIzaSyB1234567890abcdef"))
    }

    @Test
    fun `a generic api key header is redacted`() {
        val redacted = LogRedactor.redact("X-Api-Key: 4f3c2b1a0987654321fedcba")

        assertEquals("X-Api-Key: REDACTED", redacted)
        assertFalse(redacted.contains("4f3c2b1a0987654321fedcba"))
    }

    @Test
    fun `a bearer authorization header is redacted`() {
        val redacted = LogRedactor.redact("Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9")

        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"))
        assertTrue(redacted.contains("Bearer"))
    }

    @Test
    fun `a bearer value broken across a json escape is masked whole`() {
        // A log line is one physical line. The gateway json logger
        // (LOG_FORMAT=json, internal/log/log.go output() marshals the
        // whole entry) writes a newline inside a logged string as the
        // two characters backslash + `n`, and the redactor walks that
        // wire text, not the decoded string - the same reason
        // PEM_KEY's body class and PARAM_PATTERN's separator admit the
        // backslash. The bearer value class did not, so the match
        // stopped at the escape and the tail of the value - the
        // credential - survived on the line the operator shares.
        val line =
            """{"level":"INFO","tag":"proxy","msg":"upstream auth","headers":"Authorization\": \"Bearer eyJhbGciOiJSUzI1NiIsImtpZCI6IjEyMyJ9\n.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdef0123456789\"}"""

        val redacted = LogRedactor.redact(line)

        assertFalse(
            "the bearer tail survived the escaped value",
            redacted.contains("eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdef0123456789"),
        )
        assertTrue(
            "the scheme stays so the header still reads",
            redacted.contains("Bearer"),
        )
        assertTrue(
            "the rest of the record survives",
            redacted.contains("upstream auth"),
        )
    }

    @Test
    fun `a bearer token carrying the gateway tilde is masked whole`() {
        // The gateway is the contract: its own `bearerTokenRe`
        // (internal/guardrails/detectors.go:183) admits `~` in the value
        // class. AUTH_HEADER omitted it, so a live token carrying one
        // had its head replaced and its tail written to the shared log
        // verbatim.
        val line = "Authorization: Bearer ab12cd34ef56gh78ij90~kl12mn34op56qr78st90"

        val redacted = LogRedactor.redact(line)

        assertFalse(
            "the token tail survived the mask",
            redacted.contains("kl12mn34op56qr78st90"),
        )
        assertTrue(
            "the scheme stays so the header still reads",
            redacted.contains("Bearer"),
        )
    }

    @Test
    fun `a basic authorization header is redacted`() {
        // AUTH_HEADER matched only the bearer scheme, so a logged
        // `Authorization: Basic ***` header dump - the shape every
        // provider that does not use bearer sends - left the whole
        // credential in the exported and shared log.
        assertEquals(
            "authorization: Basic REDACTED",
            LogRedactor.redact("authorization: Basic dXNlcj...ZA=="),
        )
    }

    @Test
    fun `a non bearer auth header label is redacted`() {
        // The same gap covers the other labels a header dump carries
        // the credential under: proxy-authorization and x-auth-token.
        assertEquals(
            "Proxy-Authorization: Basic REDACTED",
            LogRedactor.redact("Proxy-Authorization: Basic dXNlcj...ZA=="),
        )
        assertEquals(
            "X-Auth-Token: REDACTED",
            LogRedactor.redact("X-Auth-Token: 9f8e7d6c5b4a3210fedcba"),
        )
    }

    // --- Body shapes: a logged request body ---------------------------------

    @Test
    fun `a refresh token in a json body is redacted`() {
        val line = """{"grant_type":"refresh_token","refresh_token":"1//0abcdefghij"}"""
        val redacted = LogRedactor.redact(line)

        assertEquals("""{"grant_type":"refresh_token","refresh_token":"REDACTED"}""", redacted)
        // The grant_type *value* is the literal string "refresh_token", not a
        // credential: only the field carrying a value is redacted.
        assertTrue(redacted.contains(""""grant_type":"refresh_token""""))
    }

    @Test
    fun `a client secret in a json body is redacted`() {
        val redacted = LogRedactor.redact("""{"client_secret": "GOCSPX-1234567890abcdef", "grant_type": "authorization_code"}""")

        assertEquals("""{"client_secret": "REDACTED", "grant_type": "authorization_code"}""", redacted)
    }

    @Test
    fun `a quoted secret value holding spaces is masked to the closing quote`() {
        // A logged JSON body quotes the value, and a passphrase holds spaces
        // ("correct horse battery staple"). The value class stopped at the
        // first whitespace, so only the value's first word was replaced and
        // the strong half of the credential survived the export and the
        // share. A quoted separator must mask to the closing quote.
        val redacted = LogRedactor.redact("\"password\": \"correct horse battery staple\"")

        assertFalse("the value tail survived the mask", redacted.contains("horse battery staple"))
        assertEquals("\"password\": \"REDACTED\"", redacted)
    }

    @Test
    fun `a quoted secret value with no closing quote is masked to end of line`() {
        // The quoted shape also has to cover the record that ends before a
        // closing quote is ever written - a truncated line, or the escaped
        // body a json logger cuts at the entry boundary.
        val redacted = LogRedactor.redact("\"password\": \"correct horse battery staple")

        assertFalse("the value tail survived the mask", redacted.contains("horse battery staple"))
        // No closing quote existed in the record, so none is invented: the
        // mask may remove credential bytes, never add shape to the line.
        assertEquals("\"password\": \"REDACTED", redacted)
    }

    @Test
    fun `a quoted mask stops at its closing quote and the rest of the body survives`() {
        // The over-redaction half of the contract: the quoted value class
        // must not swallow the fields after the credential, or the
        // diagnostic half of the log line is gone.
        val redacted =
            LogRedactor.redact("""{"password": "correct horse battery staple", "grant_type": "authorization_code"}""")

        assertFalse(redacted.contains("horse battery staple"))
        assertEquals(
            """{"password": "REDACTED", "grant_type": "authorization_code"}""",
            redacted,
        )
    }

    @Test
    fun `a form-encoded token request is redacted without eating the grant type`() {
        val line = "POST /token grant_type=refresh_token&refresh_token=1//0abcdefghij&client_secret=GOCSPX-1234567890abcdef"
        val redacted = LogRedactor.redact(line)

        assertEquals(
            "POST /token grant_type=refresh_token&refresh_token=REDACTED&client_secret=REDACTED",
            redacted,
        )
    }

    @Test
    fun `a bare provider key is redacted`() {
        val redacted = LogRedactor.redact("upstream answered with key AIzaSyB1234567890abcdefgh in the body")

        assertEquals("upstream answered with key REDACTED in the body", redacted)
    }

    // --- Bare provider key shapes the gateway also detects -----------------

    @Test
    fun `a huggingface token is redacted`() {
        // `hf_` + 34+ alnum is `hfTokenRe` in the gateway's detectors.go
        // (internal/guardrails/detectors.go:170). The scheme behind it
        // ("Authorization: token ...") is not `bearer`, so the header
        // pattern does not reach the value and the bare shape is the only
        // catcher.
        val redacted = LogRedactor.redact("request carried hf_0123456789abcdefghij0123456789abcd in a header dump")

        assertEquals("request carried REDACTED in a header dump", redacted)
    }

    @Test
    fun `github classic and fine-grained tokens are redacted`() {
        // `githubTokenRe`, detectors.go:172 - ghp/gho/ghu/ghs/ghr_ + 36,
        // and github_pat_ + 22.
        assertEquals(
            "pushed with REDACTED and REDACTED",
            LogRedactor.redact("pushed with ghp_0123456789abcdefghij0123456789abcdef and github_pat_0123456789ABCDEFGH1234"),
        )
    }

    @Test
    fun `a slack token is redacted`() {
        // `slackTokenRe`, detectors.go:174 - xoxb/xoxa/xoxp/xoxr- + 10+.
        assertEquals(
            "posted with REDACTED to the channel",
            LogRedactor.redact("posted with xoxb-1234567890abcdef to the channel"),
        )
    }

    @Test
    fun `an aws access key id is redacted`() {
        // `awsAccessKeyRe`, detectors.go:176 - AKIA (long-term) / ASIA (STS)
        // followed by exactly 16 uppercase or digits. AWS SigV4 request logs
        // carry it bare in the credential scope.
        assertEquals(
            "signed with REDACTED in scope",
            LogRedactor.redact("signed with AKIAIOSFODNN7EXAMPLE in scope"),
        )
    }

    @Test
    fun `a lookalike too short to be a credential shape survives unchanged`() {
        // Each bare shape has the gateway's own length floor; a shorter run
        // is ordinary log text and must survive, like every other negative.
        assertEquals("AKIAIOSFODNN7EXAMPL", LogRedactor.redact("AKIAIOSFODNN7EXAMPL"))
        assertEquals("xoxb-123", LogRedactor.redact("xoxb-123"))
        assertEquals("hf_short", LogRedactor.redact("hf_short"))
    }

    // --- Private key: the gateway's own PEM detector ------------------------

    @Test
    fun `a private key field in a json body is redacted`() {
        // `private_key` is a label the gateway's own secret detector masks
        // (`labelledSecretRe`, internal/guardrails/detectors.go), and the
        // gateway logs request bodies too. Neither `key` (no \b inside the
        // longer word) nor `private_token` reaches the value, so the
        // credential survived a shared log.
        val line = """{"private_key": "AAAABBBBCCCCDDDD11112222"}"""
        val redacted = LogRedactor.redact(line)

        assertEquals("""{"private_key": "REDACTED"}""", redacted)
        assertTrue("the field name must survive so the log reads", redacted.contains("private_key"))
    }

    @Test
    fun `a pem private key block is masked whole`() {
        // A Vertex service-account key file, or an operator-generated key,
        // echoed back in a logged body. The label alone is not enough: the
        // value class stops at the whitespace inside the PEM header, so the
        // base64 body - the credential itself - needs the whole block
        // masked. The bare `PRIVATE KEY` PKCS#8 form is included: it is what
        // OpenSSL writes by default.
        val line = "{\"private_key\": \"-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA7Z1k\n-----END RSA PRIVATE KEY-----\", \"type\": \"service_account\"}"
        val redacted = LogRedactor.redact(line)

        assertFalse("the base64 body is the credential", redacted.contains("MIIEowIBAAKCAQEA7Z1k"))
        assertFalse("the delimiter marks where the key starts", redacted.contains("-----BEGIN"))
        assertTrue("the field name stays so the log reads", redacted.contains("private_key"))
        assertTrue("the rest of the body survives", redacted.contains("service_account"))
    }

    @Test
    fun `a json-escaped pem block in a one-line logged body is masked whole`() {
        // A log line is one physical line. Go's JSON marshaller never writes a
        // raw newline inside a string, and org.json escapes it the same way,
        // so a service-account key in a logged body (LOG_FORMAT=json, or any
        // JSON-shaped line) carries its PEM with literal `\n` two-character
        // escapes instead of real newlines. The redactor sees that wire text,
        // not the decoded JSON: the block class does not admit the backslash,
        // so it stops at the first escape, the label match then stops at the
        // space inside the BEGIN header, and the base64 body - the credential
        // itself - survives on the line the operator shares.
        val line =
            "{\"type\": \"service_account\", \"private_key\": \"-----BEGIN PRIVATE KEY-----\\nMIIEowIBAAKCAQEA7Z1k\\n-----END PRIVATE KEY-----\"}"

        val redacted = LogRedactor.redact(line)

        assertFalse("the base64 body is the credential", redacted.contains("MIIEowIBAAKCAQEA7Z1k"))
        assertFalse("no delimiter fragment survives", redacted.contains("-----"))
        assertTrue("the field name stays so the log reads", redacted.contains("private_key"))
        assertTrue("the rest of the body survives", redacted.contains("service_account"))
    }

    @Test
    fun `a labelled secret inside a json-escaped logged body is redacted`() {
        // A log line is one physical line. The gateway json logger
        // (LOG_FORMAT=json, internal/log/log.go output()) marshals the whole
        // entry, so a body it logs as a KV - the `body` string in
        // handlers/chat/antigravity_quota_refresh.go, the request-body
        // `preview` in proxy/gemini.go - arrives with every inner quote
        // written as backslash + quote. The separator group of
        // PARAM_PATTERN admits a bare quote only, so the label match never
        // reaches its own [:=] and the credential - the thing the label
        // exists to protect - survives on the line the operator shares.
        val line =
            """{"time":"2026-12-10T07:11:05Z","level":"WRN","tag":"ag_quota","msg":"quota API non-200","status":429,"body":"{\"error\":\"invalid_grant\",\"client_secret\": \"GOCSPX...cdef\"}"}"""

        val redacted = LogRedactor.redact(line)

        assertFalse("the credential survived the escaped body", redacted.contains("GOCSPX...cdef"))
        assertTrue("the field name stays so the log reads", redacted.contains("client_secret"))
        assertTrue("the rest of the line survives", redacted.contains("invalid_grant"))
        assertTrue("the log record survives", redacted.contains("ag_quota"))
    }

    // --- Negatives: ordinary log content must survive unchanged -------------

    @Test
    fun `an ordinary query string survives unchanged`() {
        val line = "GET /v1/models?limit=10&page=2 HTTP/1.1"

        assertEquals(line, LogRedactor.redact(line))
    }

    @Test
    fun `a full gateway url survives unchanged`() {
        val line = "http://127.0.0.1:20130/v1/chat/completions?model=claude-sonnet-4&stream=true"

        assertEquals(line, LogRedactor.redact(line))
    }

    @Test
    fun `an oauth callback url survives unchanged`() {
        val line = "GET /oauth/callback?code=abcd1234&redirect_uri=https://example.com/cb"

        assertEquals(line, LogRedactor.redact(line))
    }

    @Test
    fun `a param that merely starts with a secret name survives unchanged`() {
        // "token_type" and "signature_alg" carry no credential; the name must
        // be followed by a separator, not sit inside a longer word.
        assertEquals("token_type=bearer", LogRedactor.redact("token_type=bearer"))
        assertEquals("signature_alg=rsa256", LogRedactor.redact("signature_alg=rsa256"))
    }

    @Test
    fun `an ordinary header dump survives unchanged`() {
        val line = "Content-Type: application/json\nX-Request-Id: 7f3c2b1a"

        assertEquals(line, LogRedactor.redact(line))
    }

    @Test
    fun `every line is redacted in order`() {
        val lines = listOf(
            "GET /v1/chat?key=AIzaSyB1234567890abcdef&model=x",
            "GET /v1/models?limit=10",
        )

        assertEquals(
            listOf("GET /v1/chat?key=REDACTED&model=x", "GET /v1/models?limit=10"),
            LogRedactor.redact(lines),
        )
    }
}