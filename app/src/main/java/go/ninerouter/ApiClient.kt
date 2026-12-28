package go.ninerouter.app

import android.content.Context

import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Every dashboard API call the native screens make, through one client.
 *
 * Before this existed, each screen built its own `OkHttpClient` and its own
 * URL. That is why the tunnels screen answered 401 while the dashboard in the
 * WebView beside it was signed in: the WebView holds an `httpOnly` session
 * cookie this code cannot read, and the tunnel call presented no credential at
 * all.
 *
 * The credential used here is the gateway's CLI token
 * (`x-9r-cli-token`), which [CliToken] derives from the same two files the
 * gateway derives its own from. It is the one credential the login gate accepts
 * that a native client can actually obtain, and it is scoped to this device by
 * construction - it is derived from files in this app's private storage, so it
 * is worth nothing to anyone who was not handed this phone.
 *
 * Consequences worth knowing before editing:
 *
 *  - **Login is not needed for these calls.** The operator signs into the
 *    dashboard once, for the dashboard; the native screens never ask.
 *  - **A 401 over a request that carried a token means the token is stale,
 *    not that the operator mistyped a password.** It happens when the
 *    gateway's DATA_DIR changed (the operator pointed it at another
 *    directory), which regenerates `machine-id`. The client surfaces it as
 *    [Result.Unauthorized] so a screen can say that plainly instead of
 *    showing "invalid password". A 401 over a request that carried *no*
 *    token is a different thing — see [applyAuth].
 *  - **Requests are built per call, not per screen.** One timeout budget for
 *    every call, including the ones that stream a whole database export.
 */
/**
 * Covers every dashboard read: analytics aggregation, cache listings,
 * settings. In the 30s range because a timeout that fires on a legitimately
 * slow read reports "the gateway did not answer" about a gateway that was
 * answering.
 */
internal const val DEFAULT_TIMEOUT_SECONDS = 30L

/**
 * For a route that blocks on a long server-side budget rather than on query
 * time.
 *
 * `POST /api/tunnel/enable` is the only one today: it does not return
 * until `tunnel.WaitForHealth` sees the address answer, and that budget
 * is 60s. Sitting above it means the client waits for the gateway's
 * verdict instead of inventing its own cancellation - which is exactly
 * what turned an already-connected tunnel into a 500.
 */
internal const val LONG_TIMEOUT_SECONDS = 90L

/**
 * The budget [ApiClient.download] runs on by default.
 *
 * The download is the export path: it streams the whole SQLite database and
 * its WAL straight to the caller's stream. The writes that *produce* that
 * export already wait out [LONG_TIMEOUT_SECONDS] — the gateway gives them a
 * five-minute budget — so the read that pulls the artifact deserves at least
 * the same ceiling. At the 30s default a large database died mid-stream and
 * the operator read "the gateway did not answer" about a gateway that was
 * still sending.
 *
 * A pure decision, per AGENTS.md §7: no device produces it, so it is pinned
 * by `ApiClientDownloadTimeoutTest` rather than by a large-body read that
 * would have to run past the 30s default to fail.
 */
internal fun downloadTimeoutSeconds(): Long = LONG_TIMEOUT_SECONDS

class ApiClient private constructor(
    /**
     * The gateway this client talks to, resolved per call.
     *
     * A function rather than a frozen string. The operator can change the port
     * from this app, and the gateway then restarts on the new one; a client
     * built at screen-open and kept foreverized kept dialling the old port, so
     * after a Set the tunnel card read "off" while `/api/tunnel/status` on the
     * new port answered `connected`. Resolving here means the object can stay
     * long-lived - which it is, one per section - without pinning an address.
     */
    private val baseUrl: () -> String,
    /** The data directory the bound gateway derives its CLI token from. */
    private val dataDir: java.io.File,
    private val appContext: android.content.Context,
) {
    /**
     * A client for the gateway this device runs.
     *
     * Both values come from [GatewayLaunch]: the address the child listens on
     * and the data directory it derives its CLI token from, so a client cannot
     * sign for one directory while calling another.
     */
    constructor(context: Context) : this(
        { GatewayLaunch.baseUrl(context) },
        GatewayLaunch.dataDir(context),
        context,
    )

    /**
     * 30s rather than the 15s the auth client used. The tunnel enable is not the
     * only long call here - the compression analytics and the cache-entry
     * listings aggregate over the whole usage history, which on a phone's worth
     * of traffic is a few hundred milliseconds but on a year-old database is
     * seconds. A timeout that fires on a legitimate slow read reports "the
     * gateway did not answer" about a gateway that was answering.
     *
     * The read timeout is set explicitly because OkHttp's default is 10s, and
     * `POST /api/tunnel/enable` holds its response open for as long as
     * `tunnel.WaitForHealth` keeps polling - a 60s budget, 2s apart. A 10s
     * read deadline cancels the request while the tunnel is still
     * provisioning: the gateway logs `tunnel.WaitForHealth: context canceled`
     * and answers 500 for a tunnel that had already connected, and the screen
     * shows a failure over a working URL. Callers that know they are slow ask
     * for more with [call]'s timeout argument; the default covers the rest.
     */
    private val client = OkHttpClient.Builder()
        .callTimeout(DEFAULT_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(DEFAULT_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        // Redirects are not followed, either flavour. The gateway redirects
        // page routes to /login and SSO routes to an external IdP: following
        // a 302 reports the followed 200 HTML as an unparseable body - the
        // wrong diagnosis of "login required" - and a cross-host redirect
        // carries the x-9r-cli-token header every token-attaching method sets
        // to the target, which for an IdP is a third party that never needed
        // it. The 3xx is surfaced as a refusal naming the target instead.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /**
     * The client a call runs on: the shared one for the default budget, a
     * derived one when the caller asks for another.
     *
     * Derived per call rather than one shared client per timeout: OkHttp
     * shares connection pools and dispatchers through newBuilder(), so this
     * costs one small object and no extra sockets. Both [call] and [download]
     * pick their client through here, so the streaming path and the JSON path
     * cannot drift apart on their budgets again.
     */
    private fun clientFor(timeoutSeconds: Long): OkHttpClient =
        if (timeoutSeconds == DEFAULT_TIMEOUT_SECONDS) {
            client
        } else {
            client.newBuilder()
                .callTimeout(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        }

    /**
     * GETs [path] and parses the body as a JSON object.
     *
     * [path] is relative to the dashboard base URL and may start with `/`;
     * `api/...` and `/api/...` are both accepted, because the two spellings
     * already exist in this codebase and neither is worth a migration.
     */
    suspend fun get(path: String): Result = call(Request.Builder().url(url(path)).get())

    /** POSTs an empty body. For the gateway's action endpoints. */
    suspend fun post(path: String): Result =
        call(Request.Builder().url(url(path)).post(EMPTY_BODY))

    /** POSTs [body] as JSON. For the gateway's write endpoints. */
    suspend fun post(path: String, body: JSONObject): Result =
        call(Request.Builder().url(url(path)).post(jsonBody(body)))

    /**
     * POSTs [body] as JSON, waiting past [DEFAULT_TIMEOUT_SECONDS].
     *
     * For a route whose response is gated on a server-side budget rather than
     * on query time - `api/tunnel/enable` waits out `tunnel.WaitForHealth`.
     * See [LONG_TIMEOUT_SECONDS].
     */
    suspend fun postLong(path: String, body: JSONObject): Result =
        call(Request.Builder().url(url(path)).post(jsonBody(body)), LONG_TIMEOUT_SECONDS)

    /** PUTs [body] as JSON. */
    suspend fun put(path: String, body: JSONObject): Result =
        call(Request.Builder().url(url(path)).put(jsonBody(body)))

    /** DELETEs [path]. */
    suspend fun delete(path: String): Result =
        call(Request.Builder().url(url(path)).delete())

    /**
     * GETs [path] and returns the body as text, or null when nothing usable
     * came back.
     *
     * [path] is relative to the dashboard base like the other methods, or an
     * absolute `http(s)://` URL for a fallback that lives outside the
     * gateway — a fallback the dashboard no longer takes (§4.7: no
     * third-party origin). Returns null on an
     * unreachable host or a non-2xx answer rather than throwing, so a caller
     * can fall through to its next source without a catch block per one.
     *
     * The CLI token is deliberately not attached to an absolute non-gateway
     * URL: it authenticates this app to its own gateway, and sending it to a
     * third-party host would publish a credential that host never needed.
     */
    suspend fun getText(path: String): String? = withContext(Dispatchers.IO) {
        val absolute = path.startsWith("http://") || path.startsWith("https://")
        val builder = Request.Builder().url(if (absolute) path else url(path)).get()
        if (!absolute) builder.applyAuth()
        val request = builder.build()
        try {
            execute(client, request).use { resp ->
                if (!resp.isSuccessful) return@withContext null
                resp.body?.string()?.takeIf { it.isNotBlank() }
            }
        } catch (e: IOException) {
            AppLog.w(TAG, "text call unreachable", e)
            null
        }
    }

    /**
     * Downloads a file the gateway produces, writing it to [sink].
     *
     * Used for the database export, which is a zip streamed straight to disk:
     * buffering it in memory to hand a screen a `String` would hold the whole
     * database in the heap on a 1 vCPU phone.
     *
     * Defaults to [downloadTimeoutSeconds]: streaming a whole
     * database is the slow case, and the writes that produce it already wait
     * out that long. A caller that streams something else passes its own
     * budget, the same [call] takes.
     */
    suspend fun download(
        path: String,
        sink: (java.io.InputStream) -> Unit,
        timeoutSeconds: Long = downloadTimeoutSeconds(),
    ): Result =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url(url(path)).get()
            val tokenSent = builder.applyAuth()
            val request = builder.build()
            try {
                clientFor(timeoutSeconds).newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        // The body is text here, not a stream: an error body
                        // is small and is the gateway's reason, so reading it
                        // as a string keeps it instead of discarding it.
                        // 401 goes first, like [call] and [getArray]: it says
                        // the CLI token is stale, which is the one non-2xx the
                        // operator can act on and the reason download reports
                        // Refused otherwise. Dropping the cached entry here
                        // means the next call re-derives instead of presenting
                        // the credential the gateway just refused - which is
                        // only worth doing when one was presented.
                        if (resp.code == 401 && tokenSent) {
                            CliToken(appContext).invalidate(dataDir)
                            return@withContext Result.Unauthorized
                        }
                        // A 3xx is a page-route or SSO redirect the app does
                        // not follow: streaming the followed page into the
                        // sink would be an export that answers with a login
                        // form.
                        if (resp.code in 300..399) return@withContext Result.Refused(
                            resp.code,
                            redirectReason(resp.header("Location")),
                        )
                        return@withContext Result.Refused(
                            resp.code,
                            errorText(resp.body?.string().orEmpty(), resp.code),
                        )
                    }
                    val stream = resp.body?.byteStream()
                    if (stream == null) {
                        return@withContext Result.Refused(resp.code, "HTTP ${resp.code}")
                    }
                    stream.use(sink)
                    Result.Ok(JSONObject())
                }
            } catch (e: IOException) {
                AppLog.w(TAG, "download unreachable", e)
                Result.Unreachable(e.message ?: e.javaClass.simpleName)
            }
        }

    /**
     * GETs [path] and hands the response body to [onLine], one line at a
     * time, as the bytes arrive.
     *
     * For the gateway's streaming routes (`/api/translator/console-logs/stream`,
     * `/api/usage/stream`), which push Server-Sent Events for as long as the
     * caller listens. Every other read here ends in `body.string()` — one
     * buffered answer — and a route that never finishes buffering would hold
     * the whole tail in the heap on a phone. The lines are yielded inside the
     * request's scope, like [download]'s sink: the response is closed when
     * this returns, so [onLine] must not stash the stream.
     *
     * The auth and refusal handling is [call]'s: a 401 over a token the
     * gateway saw is [Result.Unauthorized], a 3xx names its target, every
     * other non-2xx carries the gateway's reason.
     *
     * The timeout is a read budget, not a total one: `callTimeout` is lifted
     * so a tail that stays alive for minutes is not cut off mid-stream, while
     * [timeoutSeconds] without a byte from the gateway is a dead gateway and
     * ends the stream as [Result.Unreachable].
     */
    suspend fun stream(
        path: String,
        onLine: (String) -> Unit,
        timeoutSeconds: Long = LONG_TIMEOUT_SECONDS,
    ): Result = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url(path)).get()
        val tokenSent = builder.applyAuth()
        val request = builder.build()
        try {
            streamClient(timeoutSeconds).newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (resp.code == 401 && tokenSent) {
                        CliToken(appContext).invalidate(dataDir)
                        return@withContext Result.Unauthorized
                    }
                    if (resp.code in 300..399) return@withContext Result.Refused(
                        resp.code,
                        redirectReason(resp.header("Location")),
                    )
                    return@withContext Result.Refused(
                        resp.code,
                        errorText(resp.body?.string().orEmpty(), resp.code),
                    )
                }
                val body = resp.body
                if (body == null) {
                    return@withContext Result.Refused(resp.code, "HTTP ${resp.code}")
                }
                body.byteStream().bufferedReader().forEachLine { line -> onLine(line) }
                Result.Ok(JSONObject())
            }
        } catch (e: IOException) {
            AppLog.w(TAG, "stream unreachable", e)
            Result.Unreachable(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * The client a [stream] runs on: the shared one's pool and dispatchers,
     * with the total-call deadline lifted and the read budget kept.
     */
    private fun streamClient(timeoutSeconds: Long): OkHttpClient =
        client.newBuilder()
            .callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
            .build()

    /**
     * GETs [path] and parses the body as a JSON array.
     *
     * Separate from [get] because the gateway's list endpoints are arrays and
     * its detail endpoints are objects, and a single method returning `Any`
     * would push that distinction onto every caller as a cast.
     *
     * A 2xx whose body is not an array is [ArrayResult.Unreadable], not an
     * empty list: the readers already draw an empty state for every non-Ok
     * answer, and a fabricated `Ok(JSONArray())` made a broken read look like
     * a gateway with nothing stored.
     */
    suspend fun getArray(path: String): ArrayResult = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url(path)).get()
        val tokenSent = builder.applyAuth()
        val request = builder.build()
        try {
            execute(client, request).use { resp ->
                val text = resp.body?.string().orEmpty()
                when {
                    resp.isSuccessful -> parseArray(text, resp.code)
                    // See [call]: only a token the gateway saw can be stale.
                    resp.code == 401 && tokenSent -> {
                        CliToken(appContext).invalidate(dataDir)
                        ArrayResult.Unauthorized
                    }
                    resp.code == 401 ->
                        ArrayResult.Refused(401, errorText(text, resp.code))
                    resp.code in 300..399 ->
                        ArrayResult.Refused(resp.code, redirectReason(resp.header("Location")))
                    else -> ArrayResult.Refused(resp.code, errorText(text, resp.code))
                }
            }
        } catch (e: IOException) {
            AppLog.w(TAG, "array call unreachable", e)
            ArrayResult.Unreachable(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Parses the 2xx body of a list route as the array the route promises.
     *
     * A blank body is an empty list — the gateway writes nothing for a route
     * with no rows. A non-blank body that is not an array is a broken answer:
     * it used to collapse through
     * `runCatching { JSONArray(text) }.getOrDefault(JSONArray())` into a
     * successful read of zero items, so a truncated stream or a drifted
     * contract drew "no keys" over a gateway whose answer no reader could
     * use. It is reported as [ArrayResult.Unreadable] instead, which the
     * readers already treat as "no rows" — but which no longer claims the
     * gateway answered with a valid list.
     */
    private fun parseArray(text: String, code: Int): ArrayResult {
        if (text.isBlank()) return ArrayResult.Ok(JSONArray())
        return try {
            ArrayResult.Ok(JSONArray(text))
        } catch (e: JSONException) {
            AppLog.w(TAG, "array body was not a JSON array", e)
            ArrayResult.Unreadable("HTTP $code with an unparseable array body: ${text.take(120)}")
        }
    }

    /** DELETE with an id already folded into [path]. */
    suspend fun deleteAt(path: String): Result = delete(path)

    private suspend fun call(
        builder: Request.Builder,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    ): Result = withContext(Dispatchers.IO) {
        val tokenSent = builder.applyAuth()
        val request = builder.build()
        val callClient = clientFor(timeoutSeconds)
        try {
            execute(callClient, request).use { resp ->
                // Read the body exactly once. OkHttp streams it: a second
                // string() on the same response returns "", and every
                // failure would then be reported as a bare status code
                // instead of the gateway's reason for refusing. The tunnel
                // safety gate ("enable Require login first") is the reason
                // that matters most to keep, and it was being lost this way.
                val text = resp.body?.string().orEmpty()
                when {
                    resp.isSuccessful -> parseBody(text, resp.code)
                    // Only a credential the gateway actually saw can be stale.
                    // With no token on the wire the gateway is refusing a
                    // request that presented nothing - a gateway still writing
                    // the files the token derives from - and that is not a
                    // moved DATA_DIR.
                    resp.code == 401 && tokenSent -> {
                        CliToken(appContext).invalidate(dataDir)
                        Result.Unauthorized
                    }
                    resp.code == 401 -> Result.Refused(401, errorText(text, resp.code))
                    // The app never follows a redirect, so a 3xx is a refusal
                    // that names where it pointed.
                    resp.code in 300..399 ->
                        Result.Refused(resp.code, redirectReason(resp.header("Location")))
                    // 403 is not an expired token: it is the gateway refusing
                    // the operation itself (login required for this route,
                    // tunnel access disabled, SSO-only mode). Surfaced as
                    // Refused so the operator sees the gateway's own reason.
                    else -> Result.Refused(resp.code, errorText(text, resp.code))
                }
            }
        } catch (e: IOException) {
            AppLog.w(TAG, "call unreachable", e)
            Result.Unreachable(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Attaches the CLI token when one can be derived, and reports whether it was.
     *
     * The report is the point. The token is derived from `machine-id` and
     * `auth/cli-secret`, which the gateway writes while it boots: until it has,
     * [CliToken] derives nothing and this attaches no header, so the gateway
     * answers 401 to a request that presented no credential. A 401 can therefore
     * only mean "the token is stale" when this returned true - callers that
     * answer [Result.Unauthorized] for every 401 blame a moved DATA_DIR for a
     * gateway that has not finished starting. See [ApiClientUnauthorizedTest].
     */
    private fun Request.Builder.applyAuth(): Boolean {
    val token = CliToken(appContext).token(dataDir)
    if (token.isEmpty()) return false
    header(CLI_TOKEN_HEADER, token)
    return true
}

    private fun url(path: String): String = baseUrl() + path.removePrefix("/")

    private fun jsonBody(body: JSONObject): RequestBody =
        body.toString().toRequestBody(JSON_MEDIA_TYPE)

    /**
     * Executes [request] on [client], once more when nothing answered it.
     *
     * A restarting gateway holds the port closed between the old child's
     * exit and the new child's bind (GatewayService stop/start in the same
     * process), so the connect is refused — or accepted and closed before
     * the gateway answered — and the call used to end there as
     * [Result.Unreachable]: "the gateway did not answer" in a snackbar over
     * a gateway that answered a moment later. A GET replays safely when
     * nothing answered, because no operation of the gateway's ran on it; a
     * write does not, so post/put/delete stay single-shot.
     *
     * Only [Request.method] "GET" retries — every read this client makes
     * (get, getArray, getText) is a GET and every write (post, put, delete)
     * is not. The retry is immediate, which closes the restart window only
     * when the new child already bound; a gateway still starting is answered
     * by the same Unreachable, one attempt later.
     */
    private fun execute(client: OkHttpClient, request: Request): Response {
        try {
            return client.newCall(request).execute()
        } catch (e: IOException) {
            if (request.method != "GET" || !retryable(e)) throw e
        }
        return client.newCall(request).execute()
    }

    /**
     * Whether [e] means nothing answered, so a GET may be replayed.
     *
     * OkHttp wraps the whole connect phase — refused during the restart
     * window, no route, or a connect timeout — in one ConnectException; an
     * accepted-then-closed connection is a bare IOException reading a
     * response head that never arrived. A read timeout or a canceled call
     * is not in either class: the gateway held the request, and replaying
     * it could double the caller's whole budget over a slow gateway that
     * was answering.
     */
    private fun retryable(e: IOException): Boolean = when {
        e is ConnectException -> true
        e.message?.startsWith("unexpected end of stream") == true -> true
        else -> false
    }

    /**
     * Parses the 2xx body of an object route as the object the route promises.
     *
     * A blank body is an empty object — a 204 and a route whose success
     * carries no payload both write nothing. A non-blank body that is not
     * an object is a broken answer: it used to collapse through
     * `runCatching { JSONObject(text) }.getOrElse { JSONObject() }` into
     * [Result.Ok] with every field absent, so a truncated stream, an array
     * on a route that moved to a detail shape, or an error page a middlebox
     * substituted drew all-empty fields over a gateway whose answer no
     * reader could use. It is reported as [Result.Unreadable] instead,
     * which callers already treat as a failed read.
     */
    private fun parseBody(text: String, code: Int): Result {
        if (text.isBlank()) return Result.Ok(JSONObject())
        return try {
            Result.Ok(JSONObject(text))
        } catch (e: JSONException) {
            AppLog.w(TAG, "object body was not a JSON object", e)
            Result.Unreadable("HTTP $code with an unparseable body: ${text.take(120)}")
        }
    }

    /**
     * Pulls the gateway's own words out of an error body.
     *
     * Takes the body [text] that was already read, not the [okhttp3.Response]:
     * a response body is a stream, so reading it twice yields "" the second
     * time and every refusal degrades to a bare status code. The gateway
     * reports most failures as `{"error": "..."}` - the tunnel safety gate
     * ("enable Require login first") is the one an operator has to read -
     * with a few as the OpenAI-shaped `{"error":{"message":...}}` envelope.
     */
    private fun errorText(text: String, code: Int): String {
        if (text.isBlank()) return "HTTP $code"
        return runCatching {
            val body = JSONObject(text)
            // Both shapes are in the world, and the read is typed: optString
            // stringifies a non-null value, so the object branch would answer
            // the literal braces of `{"message":"..."}` and the nested-message
            // branch below would never be reached.
            val plain = (body.opt("error") as? String)?.ifBlank { null }
            val nested = body.optJSONObject("error")?.optString("message")?.ifBlank { null }
            plain ?: nested ?: body.optString("message").ifBlank { text }
        }.getOrDefault("HTTP $code")
    }

    /**
     * The reason a 3xx is answered with: the app never follows one.
     *
     * [location] is the redirect target off the `Location` header, blank when
     * the gateway sent a 3xx with no target - which needs no destination to
     * be reported as a redirect the app did not take.
     */
    private fun redirectReason(location: String?) =
        "redirected to ${location.orEmpty()}; the app never follows a redirect"

    /** What a call came back with. Every failure names what the caller can do. */
    sealed class Result {
        /** A 2xx. [body] is the parsed JSON, or an empty object for a 204. */
        data class Ok(val body: JSONObject) : Result()

        /**
         * The gateway refused this call.
         *
         * [code] is the HTTP status; [message] is the gateway's own reason when
         * it gave one, which for this gateway is the most useful thing on the
         * screen ("login is required before exposing the gateway").
         */
        data class Refused(val code: Int, val message: String) : Result()

        /**
         * A 2xx whose body is not a JSON object.
         *
         * Not [Ok]: the object route promised an object, and answering with
         * every field absent fabricated data over a gateway whose answer was
         * broken. Not [Refused] either: the gateway accepted the call, so the
         * status code is not its verdict.
         */
        data class Unreadable(val reason: String) : Result()

        /**
         * The CLI token this app presented is no longer accepted.
         *
         * This is not a password problem and must never be reported as one. It
         * means the gateway's DATA_DIR changed under the app - a different
         * `machine-id` was generated, so the derived token no longer matches.
         *
         * Only a call that actually carried a token can answer this: a gateway
         * that has not written its credential files yet refuses a request that
         * presented nothing, and that is [Refused] with the gateway's own
         * reason instead.
         */
        data object Unauthorized : Result()

        /** Nothing answered on the port: the gateway is not running. */
        data class Unreachable(val reason: String) : Result()
    }

    private companion object {
        const val TAG = "ApiClient"
        /** Mirrors `auth.CLITokenHeader` in the gateway. */
        const val CLI_TOKEN_HEADER = "x-9r-cli-token"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val EMPTY_BODY = "".toRequestBody(JSON_MEDIA_TYPE)
    }
}

/** The gateway's list responses are arrays; this is the array counterpart. */
sealed class ArrayResult {
    data class Ok(val items: JSONArray) : ArrayResult()
    /** A 2xx whose body could not be parsed as the array the route promises. */
    data class Unreadable(val reason: String) : ArrayResult()
    data class Refused(val code: Int, val message: String) : ArrayResult()
    data object Unauthorized : ArrayResult()
    data class Unreachable(val reason: String) : ArrayResult()
}
