package go.ninerouter.app

import android.content.Context
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** Which headroom verb a control asks the gateway for. */
internal enum class HeadroomAction { START, STOP, RESTART }

/**
 * Typed dashboard API methods, one per endpoint the native screens call.
 *
 * [ApiClient] owns the HTTP plumbing — auth, error shaping, timeout — and
 * this class owns the vocabulary: one method per endpoint, with the request
 * body and response fields named so a caller never has to know the JSON shape.
 * A screen that wants the headroom status calls [headroomStatus], not
 * `api.get(HEADROOM_STATUS)`, and gets an [ApiClient.Result] rather than a
 * `JSONObject` it has to dig through.
 *
 * Every method is a `suspend fun` and every call runs on IO. The screens that
 * call these are already coroutine-aware (they collect state in a
 * `lifecycleScope`), so no additional threading is needed here.
 *
 * Adding a new endpoint: add the method here, add the response data class in
 * the same file, and the screen that uses it. Do not add a method to
 * [ApiClient] — that class is the transport, not the vocabulary.
 *
 * The class and its reset and cache-entries methods are `open` so a test can
 * hand a screen an api whose read or reset throws — the crash path the
 * caller's busy flag must survive.
 */
open class DashboardApi(
    private val api: ApiClient,
    private val changelogCache: ChangelogCache,
) {

    /**
     * An API bound to the gateway the operator's settings point at.
     *
     * The client holds the destination and cannot be re-pointed, so a screen
     * that must talk to a particular instance builds its own client with that
     * instance's port and passes it in — the same way every other screen gets
     * its API. There is deliberately no `ApiClient(context)` overload: it would
     * silently default to the primary gateway, which is the wrong one for a
     * screen that just said which instance it was acting on.
     */
    constructor(context: Context) : this(
        ApiClient(context),
        ChangelogCache(File(context.filesDir, CHANGELOG_FILE)),
    )

    // ── Settings ────────────────────────────────────────────────────────

    /**
     * The gateway's own answer to whether its dashboard gates its routes
     * behind a login, from `GET /api/settings/require-login`.
     *
     * The route is mounted outside the auth group
     * (`internal/handlers/router.go`: `status/login/logout/require-login`
     * are public so they answer before any session exists), which is what
     * makes it the one honest source for a screen that must ask instead of
     * guess. Two guesses it replaces: matching a login out of a 401 body
     * (the tunnel card's error line) and fetching the whole `/api/settings`
     * row to learn one flag (the tunnel card's local-only warning).
     *
     * `null` means the route could not be read at all — the gateway is down
     * or refused the call. A caller renders no claim rather than inventing
     * an answer about a gateway that never spoke.
     */
    suspend fun requireLogin(): LoginGate? =
        when (val r = api.get(requireLoginUrl())) {
            is ApiClient.Result.Ok -> LoginGate.from(r.body)
            else -> null
        }

    /**
     * The project change log as markdown — from the gateway's
     * `/api/changelog` alone. AGENTS.md §4.7 forbids loading anything from
     * a third-party origin, so the GitHub raw file the fallback used is
     * gone: the last copy the gateway answered, cached locally, is what a
     * silent gateway falls to, and nothing when there is none.
     */
    suspend fun changelog(): String? =
        changelogFrom(fetch = { api.getText(it) }, cache = changelogCache)

    // ── Version ───────────────────────────────────────────────────────

    /**
     * The gateway's cached version info, from `GET /api/version`.
     *
     * The route is public (`internal/handlers/router.go`: the dashboard's
     * Sidebar polls it before any session exists) and answers the updater's
     * cached `UpdateInfo` — the release the gateway is running, the newest
     * one its own updater found, and whether that is an update. This app
     * only *reads* the cache: `POST /api/version/check` is the trigger and
     * stays with the dashboard, and `POST /api/version/update` is the
     * gateway's own self-update, which would race the app's staged-binary
     * path and the restart that follows it.
     *
     * `null` means the route could not be read at all — the gateway is down
     * or refused the call. A caller renders no row rather than claiming an
     * up-to-date gateway it never heard from: an unanswered question is not
     * an answer of "up to date".
     */
    suspend fun gatewayVersion(): GatewayVersion? =
        when (val r = api.get(versionUrl())) {
            is ApiClient.Result.Ok -> GatewayVersion.from(r.body)
            else -> null
        }

    /**
     * The gateway's updater status, from `GET /api/version/status`.
     *
     * The cached read [gatewayVersion] names the newest release and says
     * nothing about the check that produced it, so a row drawn from it alone
     * cannot tell a gateway that is checking right now from one that last
     * checked days ago — the stale-cached-answer case this route exists for
     * (`internal/updater.GetStatus` answers `updateInProgress` and the
     * `lastCheckTime` of the run that filled the cache).
     *
     * A read, never a trigger: `POST /api/version/check` is the trigger and
     * stays with the gateway's own dashboard, exactly as documented on
     * [gatewayVersion]. `null` means the route could not be read at all.
     */
    suspend fun gatewayUpdateStatus(): GatewayUpdateStatus? =
        when (val r = api.get(versionStatusUrl())) {
            is ApiClient.Result.Ok -> GatewayUpdateStatus.from(r.body)
            else -> null
        }
    // ── Database maintenance ─────────────────────────────────────────
    //
    // The gateway owns the SQLite file: the app copies it for backups
    // ([DataDirBackup]) and never opens it. These three are the reads and
    // writes the gateway exposes about that file — what it measures, and
    // the two maintenance acts: vacuum the free pages back to storage, and
    // prune the usage ledger past retention. Both writes are the
    // gateway's own; the app asks and renders the answer or the refusal.

    /** The gateway's measurement of its own database file. */
    suspend fun databaseStats(): ApiClient.Result = api.get(PATH_DATABASE_STATS)

    /**
     * VACUUMs the file, answering with the size after the rewrite.
     *
     * Long-budget on purpose: the gateway bounds the rewrite at five
     * minutes, and a client that gave up at thirty seconds would report a
     * failure over a vacuum still running.
     */
    suspend fun vacuumDatabase(): ApiClient.Result =
        api.postLong(PATH_DATABASE_VACUUM, JSONObject())

    /**
     * Prunes the usage ledger past the gateway's configured retention.
     *
     * No `days` is sent: the window is the operator's policy, which the
     * gateway already stores — its 400 names the setting when retention is
     * off — and a window invented here would be a second policy the
     * dashboard cannot see.
     */
    suspend fun pruneUsageHistory(): ApiClient.Result =
        api.postLong(PATH_DATABASE_PRUNE_USAGE, JSONObject())

    /**
     * Prunes the request-details table past the gateway's retention.
     *
     * The other prune, [pruneUsageHistory], answers about the billing ledger
     * (`{pruned, carriedTokens, cutoff}`); this one answers about request
     * details (`{pruned, byAge, bySize}`) — how many rows went and why, split
     * by the age window and the size window. Both exist upstream
     * (`router.go:532-533`) and both are the operator's to run, so the app
     * surfaces both rather than guessing which one a caller meant.
     */
    suspend fun pruneRequestDetails(): ApiClient.Result =
        api.postLong(PATH_DATABASE_PRUNE, JSONObject())

    // ── API Keys ────────────────────────────────────────────────────────

    suspend fun apiKeys(): List<ApiKeyEntry> = when (val r = api.getArray("/api/keys")) {
        is ArrayResult.Ok -> ApiKeyEntry.listFrom(r.items)
        else -> emptyList()
    }

    suspend fun createApiKey(name: String): ApiClient.Result =
        api.post("/api/keys", JSONObject().put("name", name))

    suspend fun deleteApiKey(id: String): ApiClient.Result =
        api.delete(revokePath(id))

    suspend fun rotateApiKey(id: String): ApiClient.Result =
        api.post(rotatePath(id))

    /**
     * Reads one key's period budget: the resolved limits, the spend in the
     * current window, and the engine's verdict (`ok` / `approaching` /
     * `exhausted`).
     *
     * The spend is the exact statement the limiter runs per request, so the
     * number this row shows and the number that triggers a 402 are the same
     * one. A hashed key row answers 200 with a `note` instead of a spend: its
     * secret cannot be attributed in the ledger, and reporting zero would read
     * as a fresh key.
     *
     * The [ApiClient.Result] rides beside the parsed budget because the three
     * refusals this read can draw are three different facts the row used to
     * collapse into one null: a 401 says the device's CLI token is stale (the
     * gateway's DATA_DIR changed under the app), a 404 says the gateway does
     * not know this key — the credential was rotated away — and a 500 says the
     * read broke. Only an unanswered question is null; the caller draws each
     * refusal with the reason the gateway wrote.
     */
    suspend fun apiKeyBudget(id: String): ApiKeyBudgetRead =
        when (val r = api.get(budgetPath(id))) {
            is ApiClient.Result.Ok -> ApiKeyBudgetRead(ApiKeyBudget.from(r.body), r)
            else -> ApiKeyBudgetRead(null, r)
        }

    /**
     * Writes one key's token ceiling.
     *
     * A partial PUT — the gateway merges it and leaves every other governance
     * column alone, including the budget period. Only the ceiling travels:
     * [budgetBody] carries `limitTokens` and nothing else, so editing the
     * ceiling of a daily or weekly key leaves its window as it was.
     */
    suspend fun setApiKeyBudget(id: String, limitTokens: Long): ApiClient.Result =
        api.put(
            pathKey(id),
            budgetBody(limitTokens),
        )

    /**
     * Sets one key's served state.
     *
     * `PUT /api/keys/{id}/toggle` (`internal/handlers/router_dashboard_routes.go`;
     * the handler is `HandleToggleApiKey`): the body names the state to set,
     * so the call is a statement about the row it was read from rather than a
     * flip of whatever the gateway finds server-side — a nil body is what the
     * handler toggles with, and two readers of a stale list could then fight.
     * The answer carries the new `isActive`, and the auth cache is dropped
     * server-side, so a paused key stops authenticating at once.
     */
    suspend fun setApiKeyActive(id: String, active: Boolean): ApiClient.Result =
        api.put(
            togglePath(id, active),
            JSONObject().put("isActive", active),
        )

    /**
     * Lifts one key's spent quota counters.
     *
     * `POST /api/keys/{id}/reset-quota` — the route the gateway registers
     * beside the key's own path (`internal/handlers/
     * router_dashboard_routes.go`). It zeroes the spend the limiter reads, so
     * a key that exhausted its tokenQuota is served again without minting a
     * new secret. No body: the route acts on the id in the path alone.
     */
    suspend fun resetApiKeyQuota(id: String): ApiClient.Result =
        api.post(resetQuotaPath(id))

    // ── Providers ───────────────────────────────────────────────────────

    /**
     * The alias→model map, exactly as the gateway resolves it.
     *
     * `GET /api/models/alias` answers `{"aliases":{alias:model}}`: the alias
     * is the key a client sends and the model is what it resolves to, which
     * is the whole reason a house name works. The map is read, never written
     * wholesale — the two writes below are per pair, so a full-map PUT can
     * never drop a pair this screen did not show.
     */
    suspend fun modelAliases(): ApiClient.Result = api.get(PATH_MODEL_ALIAS)

    /**
     * Adds or rewrites one alias→model pair.
     *
     * `PUT /api/models/alias` with `{model, alias}` — both required, and a
     * missing half is a 400 (`models.go` HandleSetModelAlias) that
     * [setAliasBody] refuses here rather than spend a round trip on. Writing
     * an existing alias overwrites it: the map is one entry per alias, so
     * there is no "alias already taken" answer to report.
     */
    suspend fun setModelAlias(model: String, alias: String): ApiClient.Result =
        setAliasBody(model, alias)
            ?.let { api.put(PATH_MODEL_ALIAS, it) }
            ?: ApiClient.Result.Refused(400, "model and alias required")

    /**
     * Removes one alias, by key.
     *
     * The gateway takes the alias in the query (`DELETE /api/models/alias?
     * alias=`), so [deleteAliasUrl] builds the path: an alias is a free-form
     * house name, and an unencoded one would end the query at its first `?`
     * or `&`.
     */
    suspend fun deleteModelAlias(alias: String): ApiClient.Result =
        api.delete(deleteAliasUrl(alias))

    /**
     * Restores the dashboard password to the gateway default.
     *
     * No current password is sent: the caller by definition does not know it.
     * The gateway gates this on its own terms (local CLI token + loopback), so
     * a success means the hash was deleted and the default is in force; a
     * failure is refused at the gateway, not by the app.
     *
     * `{"confirm":true}` is not ceremony: the route is reachable without a
     * session because it exists for an operator who is locked out, and the body
     * is what tells an accidental call from a deliberate reset. It is also
     * rate-limited and refused from a non-local peer, so a failure here is the
     * gateway's own sentence rather than a silent no-op.
     */
    suspend fun resetPassword(): ApiClient.Result =
        api.post("/api/auth/reset-password", JSONObject().put("confirm", true))
            // A successful reset deletes the password hash, so every session
            // the gateway had is revoked with it: the cookie left in the
            // shared store is dead, and must not ride the next request.
            .also { if (it is ApiClient.Result.Ok) WebCookieJar.shared.clear() }

    // ── Usage ───────────────────────────────────────────────────────────

    /**
     * The full usage payload: the totals plus success rate, cost, the
     * per-provider and per-model breakdowns, and the recent request feed.
     */
    suspend fun usageDetails(period: String = "24h"): UsageDetails =
        when (val r = api.get(usageStatsUrl(period))) {
            is ApiClient.Result.Ok -> UsageDetails.from(r.body)
            else -> UsageDetails.empty()
        }

    /**
     * The same read with the transport's own answer beside the page.
     *
     * The page alone collapses two different gateways into one empty list —
     * one that did not answer and one with no traffic in the window — so a
     * screen that must draw an error state rather than "no requests" reads
     * the result off the same single GET this method makes.
     *
     * The period rides encoded, the way `compressionUrl` and
     * `usageStatsUrl` build theirs: a label carrying `&` or `+` survives
     * the transport as itself, and a query parser then reads a shorter
     * period plus a parameter nobody asked for.
     */
    suspend fun usageRequestDetailsRead(
        period: String = "24h", offset: Int = 0, limit: Int = DETAILS_LIMIT,
    ): RequestDetailsRead =
        when (
            val r =
            api.get("/api/usage/request-details?period=${urlEnc(period)}&limit=$limit&offset=$offset")
        ) {
            is ApiClient.Result.Ok -> RequestDetailsRead(page = RequestDetailsPage.from(r.body), result = r)
            else -> RequestDetailsRead(page = RequestDetailsPage.empty(), result = r)
        }

    /** One request's full payload, for the detail sheet the web's `View` opens. */
    suspend fun usageRequestDetail(id: String): JSONObject? =
        (api.get("/api/usage/request-details/${android.net.Uri.encode(id)}")
            as? ApiClient.Result.Ok)?.body?.requestDetailBody()

    /**
     * Streams the usage ledger itself — the gateway's own CSV or JSON — to
     * [sink], from `GET /api/usage/export`
     * (`internal/handlers/router_dashboard_routes.go`: the route the web
     * dashboard's export button reads).
     *
     * The format and the window are the gateway's to resolve: this app sends
     * the two labels and formats nothing, because a second formatter here
     * would drift from the ledger the dashboard exports. The bytes ride the
     * same streaming plumbing the database backup uses ([ApiClient.download],
     * which defaults to its long budget) so a year of traffic crosses into a
     * file without ever sitting whole in the heap.
     */
    suspend fun exportUsage(format: String, period: String, sink: (InputStream) -> Unit): ApiClient.Result =
        api.download(usageExportUrl(format, period), sink)

// ── Semantic cache: entries, one delete, invalidate by model ─────────

    /**
     * One page of the semantic-cache entry list.
     *
     * The route is `/api/cache/entries` (`router.go`: the dashboard's per-entry
     * table), not the aggregate `GET /api/cache` - the aggregate answers "how
     * much is cached", this answers "which cached prompt is stale". The
     * [ApiClient.Result] is handed back whole so the caller can tell a
     * gateway that answered `{"entries":[],"pagination":{...}}` (the disabled
     * cache `getSemanticCache` falls back to) from one that refused; parsing
     * here would flatten both into an empty list.
     *
     * `h.getSemanticCache()` falls back to a disabled cache when the wiring is
     * absent, so an empty answer is the honest render, not an error.
     */
    open suspend fun cacheEntries(
        page: Int = 1,
        limit: Int = CACHE_ENTRIES_LIMIT,
        model: String? = null,
    ): ApiClient.Result {
        val query = buildString {
            append("page=").append(page)
            append("&limit=").append(limit)
            if (!model.isNullOrBlank()) append("&model=").append(urlEnc(model.trim()))
        }
        return api.get("$CACHE_ENTRIES_PATH?$query")
    }

    /**
     * Deletes one cache entry, by id or by signature.
     *
     * The gateway reads `?id=` first and falls back to `?signature=`
     * (`cache.go` HandleDeleteCacheEntry), so one parameter carries both: a
     * row whose `id` the store never assigned is deleted by its signature.
     * The returned [ApiClient.Result.Ok] body is `{"success":bool}` - false
     * when nothing matched, which is an answer, not a failure.
     */
    suspend fun deleteCacheEntry(idOrSignature: String): ApiClient.Result =
        api.delete("$CACHE_ENTRIES_PATH?id=${urlEnc(idOrSignature)}")

    /**
     * Invalidates the entries of one model, or of one cache-key prefix.
     *
     * `POST /api/cache/semantic/invalidate` - the gateway answers 400 when
     * both filters are blank, so [invalidateBody] rejects that case here
     * instead of spending the round trip. Both filters are ANDed when both
     * are set; the app only ever sends the model one.
     */
    suspend fun invalidateCacheEntries(model: String = "", prefix: String = ""): ApiClient.Result =
        invalidateBody(model, prefix)
            ?.let { api.post(CACHE_INVALIDATE_PATH, it) }
            ?: ApiClient.Result.Refused(400, "model or prefix is required")

    companion object {
        /** The web's hardcoded page size for the Request Details table. */
        const val DETAILS_LIMIT = 20

        /**
         * The semantic-cache entry routes, as the gateway registers them
         * (`internal/handlers/router.go:347-349`):
         * `GET /api/cache/entries`, `DELETE /api/cache/entries`,
         * `POST /api/cache/semantic/invalidate`.
         */
        internal const val CACHE_ENTRIES_PATH = "/api/cache/entries"
        internal const val CACHE_INVALIDATE_PATH = "/api/cache/semantic/invalidate"

        /**
         * The per-row action paths of the API-key card, one builder each.
         *
         * Named rather than spelled inline at each call site because the row's
         * two destructive verbs and its budget read are the three calls an
         * operator makes under pressure, and a typo in an interpolated path
         * 404s with a message that says nothing about which verb broke. The
         * shapes are the ones the gateway registers
         * (`internal/handlers/router.go`): the action segments hang off the
         * key's own path, and revoke is a DELETE on that path itself.
         */
        internal fun pathKey(id: String) = "/api/keys/$id"
        internal fun rotatePath(id: String) = "/api/keys/$id/rotate"
        internal fun revokePath(id: String) = "/api/keys/$id"
        internal fun budgetPath(id: String) = "/api/keys/$id/budget"
        internal fun togglePath(id: String, active: Boolean) = "/api/keys/$id/toggle"
        internal fun resetQuotaPath(id: String) = "/api/keys/$id/reset-quota"

        /**
         * One combo's own route, as the gateway registers it
         * (`internal/handlers/router.go`: `PUT /api/combos/{id}` — the update
         * — beside the `DELETE /api/combos/{id}` the delete uses).
         *
         * A function rather than a literal at the call site because the edit
         * verb is a PUT on the row's own path, and a rename that reached for
         * the collection route would POST a *new* combo instead of renaming
         * the one that was tapped: 200, two combos, one of them still wrongly
         * named.
         */
        internal fun updateComboUrl(id: String) = "/api/combos/$id"

        /** The PUT body a rename sends: the name, and nothing else. */
        internal fun renameComboBody(name: String): JSONObject =
            JSONObject().put("name", name)

        /**
         * The headroom proxy process routes, as the gateway registers them
         * (`internal/handlers/router.go`: `POST /api/headroom/{start,stop,
         * restart}`, `GET /api/headroom/status`).
         */
        internal const val HEADROOM_STATUS = "/api/headroom/status"

        /**
         * The install-log read.
         *
         * `GET /api/headroom/extras` answers the extras catalogue unless the
         * `log` query is set to `1`, which is what switches it to
         * `headroom.GetInstallLogTail(dataDir, 15)` - the tail of
         * `install.log`, not the proxy's own `proxy.log`. Built here rather
         * than spelled at the call site because that parameter is the whole
         * difference between two different answers from one route.
         */
        internal const val HEADROOM_LOG = "/api/headroom/extras?log=1"

        /**
         * The path for one headroom process control, without a query.
         *
         * A function rather than three constants so the three cannot drift
         * apart from the one route prefix the gateway mounts them on.
         */
        internal fun headroomPath(action: HeadroomAction): String =
            "/api/headroom/" + when (action) {
                HeadroomAction.START -> "start"
                HeadroomAction.STOP -> "stop"
                HeadroomAction.RESTART -> "restart"
            }

        /**
         * The gateway's batch CLI-tool status route.
         *
         * `all-statuses`, not `statuses`: the gateway registers
         * `GET /api/cli-tools/all-statuses` (internal/handlers/router.go).
         * A call to the shorter spelling 404s.
         */
        internal const val PATH_CLI_TOOL_STATUSES = "/api/cli-tools/all-statuses"

        /**
         * The gateway's cached-version route, as the gateway registers it
         * (`internal/handlers/router.go`: `GET /api/version`, the public read
         * the dashboard's Sidebar polls, mounted beside the bare `/version`
         * spelling). Built here so the test that pins the URL and the read
         * that uses it cannot drift.
         */
        internal fun versionUrl(): String = "/api/version"

        /**
         * The gateway's updater-status route, as the gateway registers it
         * (`internal/handlers/router.go`: `GET /api/version/status`, mounted
         * beside the cached-version read above). Built here, beside
         * [versionUrl], so the test that pins the URL and the read that uses
         * it cannot drift.
         */
        internal fun versionStatusUrl(): String = "/api/version/status"

        /**
         * The gateway's login-gate route, as the gateway registers it
         * (`internal/handlers/router.go`: `GET /api/settings/require-login`,
         * mounted in the public group so it answers before any session
         * exists). Built here, beside [versionUrl], so the test that pins
         * the request and the read that makes it cannot drift.
         */
        internal fun requireLoginUrl(): String = "/api/settings/require-login"

        /**
         * The gateway's database-maintenance routes
         * (internal/handlers/router.go).
         *
         * Pinned as constants for the same reason as the two above: a
         * misspelling here is a 404 on a gateway that is up, which reads
         * as "no database" rather than a typo. There are two prune routes and
         * they prune different tables: `prune` is request details
         * (`{pruned, byAge, bySize}`), `prune-usage` is the usage ledger
         * (`{pruned, carriedTokens, cutoff}`). Calling the wrong one still
         * answers 200 with a plausible number — for a table nobody asked
         * about.
         */
        internal const val PATH_DATABASE_STATS = "/api/settings/database/stats"
        internal const val PATH_DATABASE_VACUUM = "/api/settings/database/vacuum"
        internal const val PATH_DATABASE_PRUNE = "/api/settings/database/prune"
        internal const val PATH_DATABASE_PRUNE_USAGE = "/api/settings/database/prune-usage"

        /**
         * The gateway's three model-alias routes, as it registers them
         * (`internal/handlers/router.go:516-520`): `GET /api/models/alias`
         * reads the map, `PUT /api/models/alias` sets one pair,
         * `DELETE /api/models/alias?alias=` drops one.
         *
         * `alias`, singular — the plural spelling is a 404 on a gateway that
         * is up, which reads as "this gateway has no aliases" rather than a
         * typo. One path for all three verbs: the gateway mounts the three
         * methods on the same route.
         */
        internal const val PATH_MODEL_ALIAS = "/api/models/alias"

        /**
         * Percent-encodes a query value.
         *
         * Named because a period string is the only value this class puts in a
         * query string today, and `URLEncoder.encode` spelled inline at each
         * call site is what let one of them forget it. `+` is the UTF-8 space
         * form the encoder emits; the gateway's `analyticsrange` reads a period
         * label, which never carries a space, so the replacement is inert — but
         * it keeps an encoded space from becoming a `+` a parser reads as a
         * literal.
         */
        internal fun urlEnc(value: String): String =
            java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        /**
         * The scopes the gateway's policy list route accepts.
         *
         * The handler validates `scope` against exactly this set
         * (`guardrails.go`, `validGuardrailScope`) and answers 400 on
         * anything else — and a scope-less read is refused too, because a
         * policy bound to one provider or key lives under its own scope id
         * and a scope-wide list would hide it. The client therefore always
         * sends one, and these five are the whole valid set.
         */
        internal val GUARDRAIL_SCOPES =
            listOf("global", "provider", "model", "chain", "apikey")

        /**
         * The policy list route with its required `scope` query parameter.
         *
         * Built in one place so the test that pins the URL and the read
         * that uses it cannot drift: the gateway's 400 on a missing scope
         * is silent against a caller that dropped the parameter.
         */
        internal fun guardrailPoliciesUrl(scope: String): String =
            "/api/guardrails/policies?scope=${urlEnc(scope)}"

        /** The audit-log route; `limit` is the gateway's own page bound. */
        internal fun guardrailLogsUrl(limit: Int): String =
            "/api/guardrails/logs?limit=$limit"

        /**
         * The audit-trail routes, as the gateway registers them
         * (`internal/handlers/router.go:959-962`): `GET /api/audit`,
         * `GET /api/audit/verify`, `GET /api/audit/status`.
         */
        internal const val AUDIT_PATH = "/api/audit"
        internal const val AUDIT_VERIFY_PATH = "/api/audit/verify"

        /**
         * The recorder-status route, built here so the test that pins the URL
         * and the read that uses it cannot drift.
         */
        internal fun auditStatusUrl(): String = "/api/audit/status"

        /**
         * The audit-list route with its `limit` and the paging `cursor`.
         *
         * The cursor is the gateway's own `time|id` marker, and the pipe is
         * percent-encoded: an unencoded one arrives at the query parser as
         * part of the value and a decoder that splits on it first reads a
         * broken timestamp — the gateway answers 400 "invalid cursor" for
         * what looks like a corrupt continuation.
         */
        internal fun auditEntriesUrl(limit: Int, cursor: String? = null): String = buildString {
            append(AUDIT_PATH).append("?limit=").append(limit)
            if (!cursor.isNullOrBlank()) append("&cursor=").append(urlEnc(cursor))
        }

        /**
         * The rows one audit page carries.
         *
         * The gateway defaults to 100 and caps at 500; a phone card reads a
         * screenful, and the cursor is what asks for the rest.
         */
        internal const val AUDIT_LIMIT = 50

        /**
         * The compression-analytics route with its `period` query.
         *
         * The gateway registers `GET /api/analytics/compression`
         * (internal/handlers/router.go:352) and resolves the window through
         * its own `analyticsrange`, so a phone and a browser reading "7d"
         * cannot disagree about what the window holds. Built here so the test
         * that pins the URL and the read that uses it cannot drift.
         */
        internal fun compressionUrl(period: String): String =
            "/api/analytics/compression?period=${urlEnc(period)}"

        /**
         * The usage-summary route with its `period` and `views` query.
         *
         * `views` must name a breakdown the gateway defines — `none`, `model`,
         * `account`, `apiKey`, `endpoint` (`usage_stats.go`
         * `parseUsageStatsViews`). An unknown name is ignored rather than
         * rejected, so any other spelling costs the breakdowns silently: the
         * handler builds only `byProvider` and skips the rest, and a payload
         * whose `byModel` never arrives is a field [UsageDetails] carries that
         * can never be filled. `model` is the view this screen draws beside
         * providers; `byProvider` is always built, so it costs nothing extra
         * to name. Built here so the test that pins the URL and the read that
         * uses it cannot drift.
         */
        internal fun usageStatsUrl(period: String): String =
            "/api/usage/stats?period=${urlEnc(period)}&views=model"

        /**
         * The usage-ledger export route with its `format` and `period` query.
         *
         * The gateway registers `GET /api/usage/export`
         * (internal/handlers/router_dashboard_routes.go: the CSV/JSON stream).
         * Built here so the test that pins the URL and the read that uses it
         * cannot drift.
         */
        internal fun usageExportUrl(format: String, period: String): String =
            "/api/usage/export?format=${urlEnc(format)}&period=${urlEnc(period)}"

        /**
         * The one-plan route (`GET` to read it, `PUT` to write it), and the
         * companion key count.
         *
         * The gateway registers both (`internal/handlers/router.go`,
         * `/api/plans/{id}` and `/api/plans/{id}/keys`) and no screen called
         * them, so the edit path is the first caller. Built here so the test
         * that pins the URL and the reads that use it cannot drift.
         */
        internal fun planUrl(id: String): String = "/api/plans/$id"

        internal fun planKeysUrl(id: String): String = "/api/plans/$id/keys"
    }

    // ── Usage: providers and client keys ────────────────────────────────
    //
    // The three reads the dashboard's Usage page makes, which this app's own
    // Usage screens reproduce natively rather than leaving them inside the
    // WebView. Each maps to one upstream route (routes.go:314-319) and each
    // takes the same `period` the web sends, resolved by the gateway through
    // its own analyticsrange so a phone and a browser reading "7d" cannot
    // disagree about the window.

    /**
     * Per-client-key usage over [period], the way the Usage page's key panel
     * reads it.
     *
     * Totals are computed here rather than read from the response's own
     * `totals`, because a row whose key was deleted after it spent still
     * carries spend the operator has to see — and the web sums those rows the
     * same way.
     *
     * **Null is not "no spend".** An unanswered question is not an answer of
     * "nothing": a stale CLI token (the data directory moved), a refusal or an
     * unreadable body all used to map to [UsageByKey.empty], which painted a
     * card of zeroes over a gateway that had refused the read. Empty is kept
     * for a 404 alone — a gateway older than the route reports it absent, and
     * that genuinely means no per-key spend to draw. The sibling
     * [compressionAnalytics] read already answers this way, and its caller
     * draws the error line; this one now lets the caller do the same.
     */
    suspend fun usageByApiKey(period: String): UsageByKey? =
        when (val r = api.get("/api/usage/api-keys?period=${urlEnc(period)}")) {
            is ApiClient.Result.Ok -> UsageByKey.from(r.body)
            is ApiClient.Result.Refused -> if (r.code == 404) UsageByKey.empty(period) else null
            else -> null
        }

    /**
     * The compression card's read: the tokens the gateway's compression saved
     * over [period], the number the request-details rows show per row,
     * aggregated by the gateway into one window.
     *
     * `null` means the route could not be read at all — the gateway is down or
     * refused the call. A caller renders the error line rather than an empty
     * card: an unanswered question is not an answer of "nothing compressed".
     */
    suspend fun compressionAnalytics(period: String = "24h"): CompressionAnalytics? =
        when (val r = api.get(compressionUrl(period))) {
            is ApiClient.Result.Ok -> CompressionAnalytics.from(r.body)
            else -> null
        }

    // ── Console logs ────────────────────────────────────────────────────

    /** True when the gateway accepted the level. */
    suspend fun setConsoleLogLevel(level: String): Boolean =
        when (val r = api.put("/api/translator/console-logs/level", JSONObject().put("level", level))) {
            is ApiClient.Result.Ok -> true
            else -> false
        }

    /**
     * Tails the gateway's console log stream, one line at a time.
     *
     * The route is the gateway's own SSE feed (`GET
     * /api/translator/console-logs/stream`, router.go) — the same words the
     * dashboard's log panel renders, pushed as they happen. The lines go to
     * [onLine] as they arrive and the stream ends when the gateway closes it;
     * a refusal or an unreachable gateway comes back as the [ApiClient.Result]
     * [ApiClient.stream] answers with, so the caller reads one vocabulary for
     * both the lines and the failure.
     */
    suspend fun consoleLogStream(onLine: (String) -> Unit): ApiClient.Result =
        api.stream("/api/translator/console-logs/stream", onLine)

    // ── Model health ────────────────────────────────────────────────────

    /**
     * Model-health configuration, its audit log and its failure counters, in
     * one read.
     *
     * One endpoint (routes.go:272) because the dashboard settings panel renders
     * all three: the switches, what the scheduler did, and how close a model is
     * to being disabled. Splitting it would mean two requests per panel and a
     * moment where the audit and the counters disagree about which loop run
     * they belong to.
     *
     * The raw [ApiClient.Result] is returned, not a parsed fallback: a refused
     * read must stay a read that did not answer, so the caller can show the
     * gateway's reason. Answering `ModelHealth.empty()` as the failure case
     * instead turned a 401 into "the model-health loop is off and no model is
     * failing" - a verdict the gateway never returned.
     */
    suspend fun modelHealth(): ApiClient.Result = api.get("/api/models/health")

// ── Resilience: model breakers ──────────────────────────────────────

    /**
     * Per-model circuit-breaker snapshots.
     *
     * The route is `/api/model-breakers`, NOT `/api/resilience`. Upstream
     * `routes.go` registers a `/resilience` route as well, but the shipped
     * gateway answers it with `404 page not found` — its `Resilience`
     * controller is not wired into that build, so the dashboard's resilience
     * panel has nothing to read. Verified against the running gateway on
     * 2026-12-02: `/api/resilience` → 404, `/api/model-breakers` → 200
     * `{"models":[]}`.
     *
     * Answers "which models are being held back, and is any of them coming
     * back" — cooling and disabled rows first, which is the order the gateway
     * already sorts by: an operator opening this panel is looking for what is
     * refusing to work now, and a healthy model must not push that off the top.
     *
     * The raw [ApiClient.Result] is handed back rather than an `emptyList` on
     * failure: the two answers are opposites — a gateway with no breakers and
     * a gateway that refused (a stale token reads exactly like a clean
     * registry) — so the caller has to be able to tell them apart, and only
     * the result carries the gateway's own reason.
     */
    open suspend fun modelBreakers(): ApiClient.Result =
        api.get("/api/model-breakers")

    /**
     * Closes every model breaker.
     *
     * `/api/model-breakers/reset`, not `/api/resilience/reset` — the same
     * mismatch, same cause.
     */
    open suspend fun resetAllModelBreakers(): ApiClient.Result =
        api.post("/api/model-breakers/reset")

    /** Closes the breaker holding one `provider`/`model` pair back. */
    open suspend fun resetModelBreaker(provider: String, model: String): ApiClient.Result =
        api.post("/api/model-breakers/${urlEnc(provider)}/${urlEnc(model)}/reset")

    // ── Combos ──────────────────────────────────────────────────────────

    suspend fun combos(): List<ComboEntry> = when (val r = api.getArray("/api/combos")) {
        is ArrayResult.Ok -> ComboEntry.listFrom(r.items)
        else -> emptyList()
    }

    suspend fun createCombo(body: JSONObject): ApiClient.Result = api.post("/api/combos", body)

    /**
     * Renames one combo.
     *
     * The gateway's update route is a partial PUT (`HandleUpdateCombo`): a
     * field the body omits is left exactly as stored, so a rename sends the
     * name and nothing else — sending an empty `strategy` or `models` to be
     * thorough would rewrite the combo the dashboard's rules editor
     * configured. A blank name is refused by the screen before the call,
     * because the gateway reads one as "leave the name alone" and would
     * answer 200 for a rename that changed nothing.
     */
    suspend fun updateCombo(id: String, name: String): ApiClient.Result =
        api.put(updateComboUrl(id), renameComboBody(name))

    suspend fun deleteCombo(id: String): ApiClient.Result = api.delete("/api/combos/$id")

    suspend fun headroomStatus(): ApiClient.Result = api.get(HEADROOM_STATUS)

    /** Starts the headroom proxy process (a no-op when it is already up). */
    suspend fun headroomStart(): ApiClient.Result = api.post(headroomPath(HeadroomAction.START))

    /** Stops the headroom proxy process. */
    suspend fun headroomStop(): ApiClient.Result = api.post(headroomPath(HeadroomAction.STOP))

    /** Stops and starts the headroom proxy process. */
    suspend fun headroomRestart(): ApiClient.Result = api.post(headroomPath(HeadroomAction.RESTART))

    /** The tail of the headroom install log, for the on-screen preview. */
    suspend fun headroomLog(): ApiClient.Result = api.get(HEADROOM_LOG)

    // ── Security ────────────────────────────────────────────────────────

    /**
     * The credential vault's state: whether sealing is armed and how many
     * credential slots are sealed versus still plaintext.
     *
     * The body is the gateway's own map (`internal/handlers/dashboard/vault.go`,
     * `HandleGetVaultStatus`) — `{enabled, sealedCount, plaintextCount}` — so a
     * field named differently here parses as 0/false and the row would report a
     * plaintext vault on a gateway that had just sealed everything.
     *
     * `null` means the route could not be read at all — the gateway is down or
     * refused the call. A caller renders no row rather than claiming an
     * unlocked vault it never heard from: an unanswered question is not an
     * answer of "plaintext".
     */
    suspend fun vaultStatus(): VaultStatus? = when (val r = api.get("/api/vault/status")) {
        is ApiClient.Result.Ok -> VaultStatus.from(r.body)
        else -> null
    }

    /**
     * Lists the guardrail policies of one scope. The gateway's list route
     * requires `scope` (global/provider/model/chain/apikey) and hides nothing:
     * policies bound to a single provider or key live under their own scope
     * id, so a scope-less read is impossible by design.
     */
    suspend fun guardrailPolicies(scope: String): List<GuardrailPolicy> =
        when (val r = api.getArray(guardrailPoliciesUrl(scope))) {
            is ArrayResult.Ok -> GuardrailPolicy.listFrom(r.items)
            else -> emptyList()
        }

    /** The guardrail audit log: the last [limit] decisions the engine made. */
    suspend fun guardrailLogs(limit: Int = 50): List<GuardrailLog> =
        when (val r = api.getArray(guardrailLogsUrl(limit))) {
            is ArrayResult.Ok -> GuardrailLog.listFrom(r.items)
            else -> emptyList()
        }

    // ── Audit trail ─────────────────────────────────────────────────────

    /**
     * The gateway's own audit rows, newest first, as the endpoint shapes them.
     *
     * One page of the log the dashboard's Audit page reads. The whole
     * [ApiClient.Result] is handed back rather than a parsed page, because an
     * unanswered read and an answered empty log are two different screens: the
     * gateway is down, or it is up with nothing recorded, and flattening both
     * into an empty list would render "no entries" over a gateway that never
     * answered.
     *
     * [cursor] is the [AuditPage.nextCursor] from the previous page — the
     * gateway's own `time|id` marker — so paging is its continuation, not a
     * second count of rows already seen.
     */
    suspend fun auditEntries(limit: Int = AUDIT_LIMIT, cursor: String? = null): ApiClient.Result {
        return api.get(auditEntriesUrl(limit, cursor))
    }

    /**
     * The recorder's counters and the configured retention, or null when the
     * route could not be read at all.
     *
     * A nil recorder answers `stats.enabled=false`, so "auditing is off" is
     * the gateway's own report — a caller renders that line rather than an
     * empty trail it would have to invent a reason for.
     */
    suspend fun auditStatus(): AuditStatus? =
        when (val r = api.get(auditStatusUrl())) {
            is ApiClient.Result.Ok -> AuditStatus.from(r.body)
            else -> null
        }

    /**
     * Recomputes the hash chain the gateway wrote. Answers the report
     * (`{ok, chains, entries, breaks}`), or 503 with "audit trail is not
     * enabled on this gateway" — the latter is the answer to read as
     * unavailable, not as a broken chain.
     */
    suspend fun auditVerify(): ApiClient.Result = api.get(AUDIT_VERIFY_PATH)

    // ── Plans ───────────────────────────────────────────────────────────

    suspend fun plans(): List<PlanEntry> = when (val r = api.get("/api/plans")) {
        is ApiClient.Result.Ok -> PlanEntry.listFrom(r.body.optJSONArray("plans") ?: JSONArray())
        else -> emptyList()
    }

    /**
     * One plan as the gateway stores it, for the edit sheet that opens from a
     * row of [plans].
     *
     * The list row carries only three of the plan's columns; a form that
     * wrote from the row alone would reset every other column to zero, because
     * the gateway reads a sent field as a deliberate value. So the edit path
     * reads this first (a blind PUT loses fields), and null means the gateway
     * did not answer with the plan rather than a plan with empty fields.
     */
    suspend fun planDetail(id: String): PlanDetail? =
        (api.get(planUrl(id)) as? ApiClient.Result.Ok)?.body?.let(PlanDetail::from)

    /**
     * Writes the fields the edit sheet holds and answers with the stored plan.
     *
     * The route is a partial update: an omitted field keeps its stored value,
     * which is what lets the sheet send the two limits and the name only and
     * leave the period, the alert threshold and the model allowlist to the
     * dashboard's full editor (AGENTS.md 4.7).
     */
    suspend fun updatePlan(id: String, body: JSONObject): ApiClient.Result =
        api.put(planUrl(id), body)

    /**
     * How many keys inherit the plan, shown beside the edit form.
     *
     * Null when the gateway did not answer, which is a different fact from
     * zero keys: the dashboard uses this same count to explain the 409 a
     * delete of a plan in use gets.
     */
    suspend fun planKeys(id: String): PlanKeys? =
        (api.get(planKeysUrl(id)) as? ApiClient.Result.Ok)?.body?.let(PlanKeys::from)

    // ── Proxy Pools ─────────────────────────────────────────────────────

    /**
     * The proxy pools. The gateway wraps the list in a `proxyPools` envelope;
     * the unwrap lives here so no caller knows the envelope exists.
     *
     * `includeUsage=true` is what the dashboard sends: without it the gateway
     * omits `boundConnectionCount`, and the page's "N bound" column would read
     * zero for every pool.
     */
    suspend fun proxyPools(includeUsage: Boolean = true): List<ProxyPool> =
        when (val r = api.get("/api/proxy-pools${if (includeUsage) "?includeUsage=true" else ""}")) {
            is ApiClient.Result.Ok -> ProxyPool.listFrom(r.body.optJSONArray("proxyPools") ?: JSONArray())
            else -> emptyList()
        }

    suspend fun testProxyPool(id: String): ApiClient.Result = api.post("/api/proxy-pools/$id/test")

    // ── CLI Tools ───────────────────────────────────────────────────────

    /**
     * The install status of every CLI tool the gateway can probe on its own
     * host (`internal/handlers/media/clitools.go`, `HandleAllStatuses`).
     *
     * One read answers the whole card: the gateway probes each binary with
     * `LookPath` on its side, and a per-tool read would be twenty requests
     * for a screen that only shows a chip per tool.
     */
    suspend fun cliToolStatuses(): List<CliToolStatus> =
        when (val r = api.get(PATH_CLI_TOOL_STATUSES)) {
            is ApiClient.Result.Ok -> CliToolStatus.listFrom(r.body)
            else -> emptyList()
        }
}

// ── Change log sources ───────────────────────────────────────────────

/**
 * The one file the locally cached change-log copy lives in, under
 * `filesDir` — not `cacheDir`, so a low-storage purge costs a download
 * rather than the last known text.
 */
internal const val CHANGELOG_FILE = "changelog.md"

/**
 * The gateway's change-log route — the only permitted source of the text
 * (§4.7: the dashboard is served by the gateway on loopback, and nothing
 * may be loaded from a third-party origin).
 */
internal const val CHANGELOG_PATH = "/api/changelog"

/**
 * Chooses the text for the Change Log: the gateway's answer, else the
 * locally cached copy, else null.
 *
 * Pure — it is the decision the device-only caller ([changelogFrom]) makes
 * its effects on, the way `execFallback` is for `startProcess`. A blank
 * answer counts as silence: the gateway answers 200 with an empty body when
 * it has no changelog, and that is the case that used to reach GitHub.
 */
internal fun chooseChangelog(gateway: String?, cached: String?): String? =
    gateway?.takeIf { it.isNotBlank() } ?: cached?.takeIf { it.isNotBlank() }

/**
 * Reads the change log: fetch [CHANGELOG_PATH] through [fetch], cache a
 * live answer, and fall to the cached copy when the gateway is silent.
 *
 * [fetch] is the only thing that touches the network and its callers pass
 * the gateway-bound `ApiClient.getText` — no other host is reachable through
 * this path. The cache file read is bounded to the silent case, so an open
 * modal with a gateway that answers does not read a 1.5 MB file for nothing.
 */
internal suspend fun changelogFrom(
    fetch: suspend (String) -> String?,
    cache: ChangelogCache,
): String? = withContext(Dispatchers.IO) {
    val gateway = fetch(CHANGELOG_PATH)?.also { cache.save(it) }
    chooseChangelog(gateway, if (gateway == null) cache.read() else null)
}

/**
 * The last copy of the change log the gateway answered, on disk, so a
 * gateway that has no changelog (or is down) still shows what it last had
 * instead of a dead end.
 *
 * Public only because [DashboardApi] takes it as a constructor parameter;
 * the two sources it mediates are what callers care about.
 */
class ChangelogCache(private val file: File) {

    fun read(): String? = runCatching {
        file.takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun save(markdown: String) {
        runCatching { file.writeText(markdown) }
    }
}

// ── Response data classes ───────────────────────────────────────────────

/**
 * What `GET /api/version` answers: the gateway's cached updater info.
 *
 * [currentVersion] is the release the gateway process is running — which
 * after a binary-only update is the staged one, not the release this APK
 * bundled — and [latestVersion] the newest release the gateway's own
 * updater has seen. [hasUpdate] is the gateway's verdict and [hasNewer] the
 * app's, because the two can disagree and a row must never name a release
 * that is not newer than the one being run: a flag left over from an
 * earlier check, or an experimental numbering a plain string compare
 * reverses (`exp.9` sorts after `exp.13`), would offer a downgrade.
 *
 * The ordering is [InAppUpdater.compare]'s — the one the release-list path
 * already sorts with — so the phone and a browser reading
 * `1.9.18-exp.13` cannot disagree about which build is newer.
 */
data class GatewayVersion(
    val currentVersion: String,
    val latestVersion: String,
    val hasUpdate: Boolean,
) {
    /** True when the gateway reports an update that is strictly newer. */
    val hasNewer: Boolean
        get() = hasUpdate && latestVersion.isNotEmpty() &&
            InAppUpdater.isNewer(latestVersion, currentVersion)

    companion object {
        fun from(body: JSONObject): GatewayVersion = GatewayVersion(
            currentVersion = body.optString("currentVersion", ""),
            latestVersion = body.optString("latestVersion", ""),
            hasUpdate = body.optBoolean("hasUpdate", false),
        )
    }
}

/**
 * What `GET /api/settings/require-login` answers: whether the dashboard
 * gates its routes behind a login, as the gateway itself sees it.
 *
 * One flag, not the settings row: the route is public, so a screen asks it
 * before any session exists instead of fetching a 60-field auth-gated row
 * for one answer. `tunnelDashboardAccess` and `authenticated` are written
 * beside it by the handler
 * (`internal/handlers/dashboard/auth.go`: `HandleRequireLogin`) and are
 * deliberately not read — the first governs a remote peer arriving through
 * the tunnel host, and the second is false on every request this app makes,
 * because the native screens authenticate with the derived CLI token rather
 * than a session cookie (`auto_login_hint`: the session cookie is
 * unreadable by the app).
 */
data class LoginGate(val requireLogin: Boolean) {
    /**
     * True when the gateway refuses to activate a tunnel: its safety gate
     * requires "Require login" on before a connector may publish it
     * (`internal/handlers/dashboard/tunnel.go`: `tunnelSafetyGate` answers
     * "security required: enable \u201cRequire login\u201d and set a custom
     * password before activating the tunnel" while it is off).
     */
    val tunnelRefused: Boolean
        get() = !requireLogin

    companion object {
        fun from(body: JSONObject): LoginGate =
            LoginGate(requireLogin = body.optBoolean("requireLogin", true))
    }
}

/**
 * What `GET /api/version/status` answers: the gateway's live updater state,
 * beside the cached version info [GatewayVersion] carries.
 *
 * [updateInProgress] is the difference the About row needed: the cached read
 * says which release is newest, and nothing about whether the check behind
 * it is still running — so a row drawn from the cache alone reports the
 * answer of a check that may have just started (or finished minutes ago) as
 * a settled fact. The remaining two fields are what a status the app reads
 * and otherwise drops has no reason to keep: [autoUpdateEnabled] is the
 * policy the gateway is running and [lastCheckTime] the stamp of the run
 * that filled the cache, RFC3339 and empty before the first check.
 */
data class GatewayUpdateStatus(
    val updateInProgress: Boolean,
    val lastCheckTime: String,
    val autoUpdateEnabled: Boolean,
) {
    companion object {
        fun from(body: JSONObject): GatewayUpdateStatus = GatewayUpdateStatus(
            updateInProgress = body.optBoolean("updateInProgress", false),
            lastCheckTime = body.optString("lastCheckTime", ""),
            autoUpdateEnabled = body.optBoolean("autoUpdateEnabled", false),
        )
    }
}

/**
 * One client API key. The gateway returns these as an array of objects with
 * the fields the Endpoint page's key table renders.
 */
data class ApiKeyEntry(
    val id: String,
    val name: String,
    val key: String,
    val keyDisplay: String,
    val isActive: Boolean,
    val usedTokens: Long,
    val tokenQuota: Long,
    val usedCount: Long,
    val rateLimitRpm: Int,
    val rateLimitTpm: Int,
    val rateLimitConcurrency: Int,
    val queueTimeoutMs: Long,
    val expiresAt: String,
    val metadata: String,
    val planId: String,
    val alertPct: Int,
    val hardCutoff: Boolean,
    val createdAt: String,
) {
    companion object {
        fun from(body: JSONObject): ApiKeyEntry = ApiKeyEntry(
            id = body.optString("id", ""),
            name = body.optString("name", ""),
            key = body.optString("key", ""),
            keyDisplay = body.optString("keyDisplay", body.optString("key", "")),
            // The gateway answers `isActive` as the int its column stores,
            // not as a JSON boolean: `apikeys.go` writes `"isActive":
            // k.IsActive` over an int column, so the wire carries 0/1.
            // Android's org.json does not coerce a number for optBoolean,
            // so a disabled key parsed back as the `true` default — the
            // API Keys card listed a revoked key as active, with its
            // display mask on the row instead of the "inactive" label.
            // The boolean shape is still accepted.
            isActive = when (val raw = body.opt("isActive")) {
                is Boolean -> raw
                is Number -> raw.toInt() != 0
                else -> true
            },
            usedTokens = body.optLong("usedTokens", 0),
            tokenQuota = body.optLong("tokenQuota", 0),
            usedCount = body.optLong("usedCount", 0),
            rateLimitRpm = body.optInt("rateLimitRpm", 0),
            rateLimitTpm = body.optInt("rateLimitTpm", 0),
            rateLimitConcurrency = body.optInt("rateLimitConcurrency", 0),
            queueTimeoutMs = body.optLong("queueTimeoutMs", 0),
            expiresAt = body.optString("expiresAt", ""),
            metadata = body.optString("metadata", ""),
            planId = body.optString("planId", ""),
            alertPct = body.optInt("alertPct", 0),
            hardCutoff = body.optBoolean("hardCutoff", false),
            createdAt = body.optString("createdAt", ""),
        )

        fun listFrom(arr: JSONArray): List<ApiKeyEntry> = (0 until arr.length())
            .map { from(arr.getJSONObject(it)) }
    }
}

/** The four answers the budget read can give a key's row. */
enum class BudgetState { OK, EXHAUSTED, HASHED, NO_LIMITS }

/**
 * One budget read: the parsed budget, and the [ApiClient.Result] it came from.
 *
 * The budget is null exactly when the gateway did not answer one, and the
 * result is what says why — the shape [RequestDetailsRead] already uses, for
 * the same reason: a null budget alone paints one "unreadable" line over a
 * stale device token, a key the gateway rotated away and a broken read,
 * which are three different things for an operator to do next.
 */
data class ApiKeyBudgetRead(
    val budget: ApiKeyBudget?,
    val result: ApiClient.Result,
)

/**
 * One key's period budget, as `GET /api/keys/{id}/budget` answers it
 * (`internal/handlers/dashboard/apikeys_budget.go`, `budgetReadPayload`).
 *
 * The row must tell four situations apart, and the response distinguishes
 * them by more than `status`:
 *
 *  - **ok** — limits are armed and spend is under them. `status` is `ok`
 *    (or `approaching`, which is still a served key).
 *  - **exhausted** — spend is at a ceiling with `hardCutoff`, so the key is
 *    being refused. This is the state the operator opened the card for.
 *  - **hashed** — the secret was hashed away, so the spend cannot be
 *    attributed in the ledger. The gateway answers 200 with a `note` and a
 *    zero spend; reading that as `ok` would report a spent key as fresh.
 *  - **no-limits** — `armed` is false: neither ceiling is set, the key is
 *    never refused, and there is no budget to show.
 *
 * [limitMicros] is micro-dollars and [limitTokens] whole tokens; a row shows
 * whichever axis the gateway armed. [remainingMicros]/[remainingTokens] are
 * the headroom the gateway computed, always present so the row never has to
 * special-case a missing field.
 */
data class ApiKeyBudget(
    val id: String,
    val limitMicros: Long,
    val limitTokens: Long,
    val period: String,
    val alertPct: Int,
    val hardCutoff: Boolean,
    val armed: Boolean,
    val spentMicros: Long,
    val spentTokens: Long,
    val remainingMicros: Long,
    val remainingTokens: Long,
    val resetAt: String,
    val status: String,
    val note: String,
) {
    /** True when either ceiling is set, i.e. there is a budget to report. */
    val hasLimits: Boolean get() = limitMicros > 0 || limitTokens > 0

    /** True when the gateway said the spend could not be measured. */
    val isHashed: Boolean get() = note.isNotEmpty()

    val state: BudgetState
        get() = when {
            isHashed -> BudgetState.HASHED
            !hasLimits -> BudgetState.NO_LIMITS
            status.equals("exhausted", ignoreCase = true) -> BudgetState.EXHAUSTED
            else -> BudgetState.OK
        }

    companion object {
        fun from(body: JSONObject): ApiKeyBudget = ApiKeyBudget(
            id = body.optString("id", ""),
            limitMicros = body.optLong("limitMicros", 0),
            limitTokens = body.optLong("limitTokens", 0),
            period = body.optString("period", ""),
            alertPct = body.optInt("alertPct", 0),
            hardCutoff = body.optBoolean("hardCutoff", false),
            armed = body.optBoolean("armed", false),
            spentMicros = body.optLong("spentMicros", 0),
            spentTokens = body.optLong("spentTokens", 0),
            remainingMicros = body.optLong("remainingMicros", 0),
            remainingTokens = body.optLong("remainingTokens", 0),
            resetAt = body.optString("resetAt", ""),
            // The payload never writes an empty status (an unarmed key reports
            // "ok"), so a blank one is a shape this parser has not seen.
            status = body.optString("status", ""),
            note = body.optString("note", ""),
        )
    }
}

/** Aggregated usage stats for a time period — the Usage page's KPI cards. */
data class UsageStats(
    val totalRequests: Long,
    val totalTokens: Long,
    val errorCount: Long,
    val avgLatencyMs: Long,
) {
    companion object {
        fun from(body: JSONObject): UsageStats {
            val prompt = body.optLong("totalPromptTokens", 0)
            val completion = body.optLong("totalCompletionTokens", 0)
            return UsageStats(
                totalRequests = body.optLong("totalRequests", 0),
                // Cached tokens are already folded into the gateway's
                // prompt total (internal/translator/response_usage.go), so
                // adding them again double counts cache-heavy traffic.
                totalTokens = prompt + completion,
                errorCount = body.optLong("totalErrors", body.optLong("errorCount", 0)),
                avgLatencyMs = recentAvgLatency(body),
            )
        }

        /**
         * The response carries no top-level avg latency; the KPI card derives
         * one from the recent feed's recorded latencies, the same rows the
         * recent-requests list shows.
         */
        private fun recentAvgLatency(body: JSONObject): Long {
            val recent = body.optJSONArray("recentRequests") ?: return 0
            var sum = 0L
            var count = 0L
            for (i in 0 until recent.length()) {
                val latency = recent.getJSONObject(i).optLong("latencyMs", 0)
                if (latency > 0) {
                    sum += latency
                    count++
                }
            }
            return if (count == 0L) 0 else sum / count
        }

        fun empty() = UsageStats(0, 0, 0, 0)
    }
}

/** One row of the recent request feed. */
data class UsageRecentRequest(
    val timestamp: String,
    val model: String,
    val provider: String,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val status: String,
    val latencyMs: Long,
) {
    companion object {
        fun from(body: JSONObject): UsageRecentRequest = UsageRecentRequest(
            timestamp = body.optString("timestamp", ""),
            model = body.optString("model", ""),
            provider = body.optString("provider", ""),
            promptTokens = body.optLong("promptTokens", 0),
            completionTokens = body.optLong("completionTokens", 0),
            cachedTokens = body.optLong("cachedTokens", 0),
            status = body.optString("status", ""),
            latencyMs = body.optLong("latencyMs", 0),
        )

        fun listFrom(arr: JSONArray): List<UsageRecentRequest> = (0 until arr.length())
            .map { from(arr.getJSONObject(it)) }
    }
}

/** One provider (or model) bucket inside a usage breakdown map. */
data class UsageBucket(
    val name: String,
    val requests: Long,
    val promptTokens: Long,
    val completionTokens: Long,
    val cachedTokens: Long,
    val cost: Double,
) {
    /** The bucket's total, the same sum the KPI card's token figure uses. */
    val tokens: Long get() = promptTokens + completionTokens

    companion object {
        fun from(name: String, body: JSONObject): UsageBucket = UsageBucket(
            name = name,
            requests = body.optLong("requests", 0),
            promptTokens = body.optLong("promptTokens", 0),
            completionTokens = body.optLong("completionTokens", 0),
            cachedTokens = body.optLong("cachedTokens", 0),
            cost = body.optDouble("cost", 0.0),
        )
    }
}

/**
 * The full usage payload the Usage page renders: the KPI totals, the success
 * rate and cost the web dashboard adds, per-provider and per-model breakdowns,
 * the recent request feed, and the provider the last error came from.
 */
/**
 * One row of the Request Details table, the web's 12-column row reduced to
 * what a card can carry without truncating: when, who, which provider and
 * model, how long, what it cost, and the two badges the operator scans for
 * (loop warning, tokens saved).
 */
data class RequestDetailRow(
    val id: String,
    val timestamp: String,
    val provider: String,
    val model: String,
    val account: String,
    val person: String,
    val statusCode: Int,
    val status: String,
    val durationMs: Long,
    val ttftMs: Long?,
    val cost: Double,
    val promptTokens: Long,
    val completionTokens: Long,
    val savedTokens: Long,
    val loopWarning: Boolean,
    val detailError: String,
) {
    companion object {
        fun from(body: JSONObject): RequestDetailRow {
            // The gateway nests both measurements (`internal/handlers/usage_stats.go`,
            // `detailListItem`): `latency` is an object with `ttft` and `total`,
            // and `tokens` holds the prompt/completion counts. Reading them off
            // the top level parsed every row as zero duration and zero tokens.
            val latency = body.optJSONObject("latency")
            val tokens = body.optJSONObject("tokens")
            return RequestDetailRow(
                id = body.optString("id", body.optString("requestId", "")),
                timestamp = body.optString("timestamp", body.optString("createdAt", "")),
                provider = body.optString("provider", ""),
                model = body.optString("model", ""),
                account = body.optString("account", body.optString("accountEmail", "")),
                person = body.optString("person", body.optString("persona", "")),
                statusCode = body.optInt("statusCode", body.optInt("status", 0)),
                status = body.optString("status", ""),
                durationMs = latency?.optLong("total", body.optLong("durationMs", 0))
                    ?: body.optLong("durationMs", 0),
                ttftMs = latency?.optLong("ttft", 0)
                    ?.takeIf { it > 0 }
                    ?: body.optLong("ttftMs", 0).takeIf { it > 0 },
                cost = body.optDouble("cost", 0.0),
                // The gateway writes the token counts snake_case off the
                // stored `TokensJSON` (`detailListItem`): `prompt_tokens`,
                // `completion_tokens`, `saved_tokens`, with `input_tokens`
                // /`output_tokens` as the Anthropic spellings. Reading the
                // camelCase names parsed every live row as zero tokens, so
                // the badges this row exists for never appeared.
                promptTokens = tokens?.tokenCount("prompt_tokens", "input_tokens", "promptTokens")
                    ?: body.optLong("promptTokens", 0),
                completionTokens = tokens?.tokenCount("completion_tokens", "output_tokens", "completionTokens")
                    ?: body.optLong("completionTokens", 0),
                savedTokens = tokens?.tokenCount("saved_tokens", "savedTokens")
                    ?: body.optLong("savedTokens", 0),
                // A loop warning is the gateway's text, not a flag: a row
                // either carries the explanation or nothing.
                loopWarning = body.optString("loopWarning").isNotEmpty() ||
                    body.optBoolean("loopWarning", false),
                // The web has 14 status codes and a separate error field; a row's
                // error is whichever of the two the gateway filled in.
                detailError = body.optString("error", body.optString("detailError", "")),
            )
        }

        fun listFrom(arr: JSONArray): List<RequestDetailRow> =
            (0 until arr.length()).map { from(arr.getJSONObject(it)) }

        /**
         * The first of [keys] the body actually carries.
         *
         * `has` before the read: an absent key must fall through to the next
         * spelling, while a present one holding 0 is a real zero the gateway
         * answered.
         */
        private fun JSONObject.tokenCount(vararg keys: String): Long? =
            keys.firstOrNull { has(it) }?.let { optLong(it) }
    }
}

/** The one request a detail body answers, under its `detail` key. */
internal fun JSONObject.requestDetailBody(): JSONObject? = optJSONObject("detail")

/**
 * The status as the gateway states it: the code when it sent one, the word
 * when it did not. The web's `formatDetailStatus` reads the same pair.
 */
internal fun RequestDetailRow.statusLabel(): String = when {
    statusCode > 0 -> statusCode.toString()
    status.isNotEmpty() -> status
    else -> ""
}

/** One page of the Request Details table, with the total the header shows. */
data class RequestDetailsPage(
    val rows: List<RequestDetailRow>,
    val total: Int,
    /** How many rows the gateway skipped before this page, from its envelope. */
    val offset: Int,
    /** True when the gateway holds rows past this page. */
    val hasMore: Boolean,
) {
    companion object {
        fun from(body: JSONObject): RequestDetailsPage {
            val offset = body.optInt("offset", 0)
            val rows = RequestDetailRow.listFrom(
                body.optJSONArray("requests")
                    ?: body.optJSONArray("details")
                    ?: body.optJSONArray("rows")
                    ?: JSONArray(),
            )
            val total = body.optInt("total", body.optInt("totalRecorded", 0))
            return RequestDetailsPage(rows, total, offset, offset + rows.size < total)
        }

        fun empty() = RequestDetailsPage(emptyList(), 0, 0, false)
    }
}

/**
 * One Request Details read: the page, and whether the gateway answered at all.
 *
 * The page is a value even on a failure (an empty one), so a caller that only
 * wants the rows reads [page]; a caller that must say "the gateway did not
 * answer" instead of "no requests" reads [result].
 */
data class RequestDetailsRead(
    val page: RequestDetailsPage,
    val result: ApiClient.Result,
)

data class UsageDetails(
    val stats: UsageStats,
    val successRate: Double?,
    val totalCost: Double,
    val totalPromptTokens: Long,
    val totalCompletionTokens: Long,
    val totalCachedTokens: Long,
    val byProvider: List<UsageBucket>,
    val byModel: List<UsageBucket>,
    val recentRequests: List<UsageRecentRequest>,
    val errorProvider: String,
) {
    companion object {
        fun from(body: JSONObject): UsageDetails {
            val rate = if (body.isNull("successRate")) null else body.optDouble("successRate")
            return UsageDetails(
                stats = UsageStats.from(body),
                successRate = rate,
                totalCost = body.optDouble("totalCost", 0.0),
                totalPromptTokens = body.optLong("totalPromptTokens", 0),
                totalCompletionTokens = body.optLong("totalCompletionTokens", 0),
                totalCachedTokens = body.optLong("totalCachedTokens", 0),
                byProvider = bucketsFrom(body.optJSONObject("byProvider")),
                byModel = bucketsFrom(body.optJSONObject("byModel")),
                recentRequests = UsageRecentRequest.listFrom(
                    body.optJSONArray("recentRequests") ?: JSONArray(),
                ),
                errorProvider = body.optString("errorProvider", "").orEmpty(),
            )
        }

        private fun bucketsFrom(obj: JSONObject?): List<UsageBucket> {
            obj ?: return emptyList()
            return obj.keys().asSequence()
                .map { UsageBucket.from(it, obj.getJSONObject(it)) }
                .sortedByDescending { it.requests }
                .toList()
        }

        fun empty() = UsageDetails(
            UsageStats.empty(), null, 0.0, 0, 0, 0,
            emptyList(), emptyList(), emptyList(), "",
        )
    }
}

/** One combo (model group with a strategy). */
data class ComboEntry(
    val id: String,
    val name: String,
    val strategy: String,
    val modelCount: Int,
) {
    companion object {
        fun from(body: JSONObject): ComboEntry = ComboEntry(
            id = body.optString("id", ""),
            name = body.optString("name", ""),
            strategy = body.optString("strategy", ""),
            modelCount = modelCount(body),
        )

        fun listFrom(arr: JSONArray): List<ComboEntry> = (0 until arr.length())
            .map { from(arr.getJSONObject(it)) }

        /**
         * How many models the combo carries.
         *
         * The gateway stores the model list as a JSON *string* —
         * `models.Combo.Models` is a string column, so the handler writes
         * `"models": "[\"a\",\"b\"]"`. `optJSONArray` reads null off every
         * combo and reported zero forever. Both shapes are accepted because
         * the create endpoint normalises either one: an array decodes
         * directly, a string is decoded once first, and a value that decodes
         * to nothing counts as zero rather than throwing the whole list.
         */
        private fun modelCount(body: JSONObject): Int {
            body.optJSONArray("models")?.let { return it.length() }
            val raw = body.optString("models", "")
            if (raw.isBlank()) return 0
            return runCatching { JSONArray(raw).length() }.getOrDefault(0)
        }
    }
}

/**
 * One guardrail policy row (Security page). `config` is the JSON string the
 * gateway stores verbatim — `{detectors: [...], action: ...}` — so the
 * action/detectors are parsed where they are rendered rather than flattened
 * here, which would lose the detectors.
 */
data class GuardrailPolicy(
    val id: String,
    val name: String,
    val scope: String,
    val scopeId: String,
    val enabled: Boolean,
    val config: String,
    val createdAt: String,
) {
    /** `{detectors, action, customPatterns}` parsed out of [config]. */
    val detectors: List<String>
    val action: String

    init {
        val parsed = runCatching { JSONObject(config) }.getOrNull()
        val rawDetectors = parsed?.optJSONArray("detectors")
        detectors = if (rawDetectors == null) {
            emptyList()
        } else {
            (0 until rawDetectors.length()).map { rawDetectors.optString(it) }
        }
        action = parsed?.optString("action", "log_only").orEmpty().ifBlank { "log_only" }
    }

    companion object {
        fun from(body: JSONObject) = GuardrailPolicy(
            id = body.optString("id", ""),
            name = body.optString("name", ""),
            scope = body.optString("scope", "global"),
            scopeId = body.optString("scopeId", ""),
            enabled = body.optBoolean("enabled", true),
            config = body.optString("config", "{}"),
            createdAt = body.optString("createdAt", ""),
        )

        fun listFrom(arr: JSONArray): List<GuardrailPolicy> = (0 until arr.length())
            .map { from(arr.getJSONObject(it)) }
    }
}

/** One guardrail audit-log entry: which detector fired, with which action. */
data class GuardrailLog(
    val id: String,
    val detector: String,
    val direction: String,
    val action: String,
    val severity: String,
    val reason: String,
    val createdAt: String,
) {
    companion object {
        fun from(body: JSONObject) = GuardrailLog(
            id = body.optString("id", ""),
            detector = body.optString("detector", ""),
            direction = body.optString("direction", ""),
            action = body.optString("action", ""),
            severity = body.optString("severity", ""),
            reason = body.optString("reason", ""),
            createdAt = body.optString("createdAt", ""),
        )

        fun listFrom(arr: JSONArray): List<GuardrailLog> = (0 until arr.length())
            .map { from(arr.getJSONObject(it)) }
    }
}

/**
 * One plan (policy template for API keys).
 *
 * Field names are the gateway's (`internal/handlers/dashboard/plans.go`,
 * `planResponse`): `limitTokens` for the token quota and `rpmLimit` for the
 * request-per-minute cap. The list endpoint wraps them in a `plans` envelope,
 * which [plans] unwraps.
 */
data class PlanEntry(
    val id: String,
    val name: String,
    val limitTokens: Long,
    val rpmLimit: Int,
) {
    companion object {
        fun from(body: JSONObject) = PlanEntry(
            id = body.optString("id", ""),
            name = body.optString("name", ""),
            limitTokens = body.optLong("limitTokens", 0),
            rpmLimit = body.optInt("rpmLimit", 0),
        )

        fun listFrom(arr: JSONArray): List<PlanEntry> = (0 until arr.length())
            .map { from(arr.getJSONObject(it)) }
    }
}

/**
 * One plan as `GET /api/plans/{id}` answers it: every column the gateway
 * stores, not the three [PlanEntry] carries.
 *
 * The edit sheet reads this before it writes, because the gateway's PUT is a
 * partial update that reads a sent field as a deliberate value — a form that
 * wrote the row's three columns alone would zero the period, the alert
 * threshold and the model allowlist. So the read is the whole row.
 *
 * Every number and the cutoff flag are nullable on purpose: a field the
 * gateway omitted is absent, and absent is not zero. Zero is a real value the
 * gateway stores (an unlimited plan carries 0 for its caps), and a parser
 * that collapsed the two would fill the form with a zero the operator then
 * writes back over a stored limit.
 */
data class PlanDetail(
    val id: String,
    val name: String,
    val description: String,
    val limitMicros: Long?,
    val limitTokens: Long?,
    val rpmLimit: Int?,
    val tpmLimit: Int?,
    val rphLimit: Int?,
    val rpdLimit: Int?,
    val concurrencyLimit: Int?,
    val period: String?,
    val alertPct: Int?,
    val hardCutoff: Boolean?,
    val allowedModels: List<String>,
) {
    companion object {
        fun from(body: JSONObject) = PlanDetail(
            id = body.optString("id", ""),
            name = body.optString("name", ""),
            description = body.optString("description", ""),
            limitMicros = body.optLongOrNull("limitMicros"),
            limitTokens = body.optLongOrNull("limitTokens"),
            rpmLimit = body.optIntOrNull("rpmLimit"),
            tpmLimit = body.optIntOrNull("tpmLimit"),
            rphLimit = body.optIntOrNull("rphLimit"),
            rpdLimit = body.optIntOrNull("rpdLimit"),
            concurrencyLimit = body.optIntOrNull("concurrencyLimit"),
            period = body.optStringOrNull("period"),
            alertPct = body.optIntOrNull("alertPct"),
            hardCutoff = body.optBooleanOrNull("hardCutoff"),
            allowedModels = body.optJSONArray("allowedModels")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }
            } ?: emptyList(),
        )
    }
}

/** The key count `GET /api/plans/{id}/keys` answers, beside the edit form. */
data class PlanKeys(
    val planId: String,
    val keys: Int,
) {
    companion object {
        fun from(body: JSONObject) = PlanKeys(
            planId = body.optString("id", ""),
            keys = body.optInt("keys", 0),
        )
    }
}

/** A field the gateway omitted is null, not zero; a zero it sent stays zero. */
private fun JSONObject.optLongOrNull(key: String): Long? =
    if (has(key) && !isNull(key)) optLong(key) else null

private fun JSONObject.optIntOrNull(key: String): Int? =
    if (has(key) && !isNull(key)) optInt(key) else null

private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
    if (has(key) && !isNull(key)) optBoolean(key) else null

private fun JSONObject.optStringOrNull(key: String): String? =
    if (has(key) && !isNull(key)) optString(key) else null

/**
 * One proxy pool entry. `type` is the gateway's field name (`http`, `socks5`,
 * `vercel`, `cloudflare`, `deno`, `netlify`); the row labels it "protocol".
 * `testStatus` is `passed`/`failed`/`unknown`, and `latency` is what the last
 * test measured (0 when untested or failed — the gateway stores 0 there too).
 *
 * `noProxy`, `strictProxy`, `lastTestedAt` and `boundConnectionCount` are part
 * of the same row the dashboard renders and the same edit form it saves, so
 * they are read here rather than re-fetched per page: the Providers, Combos
 * and Media pages all badge a connection with this pool, and a proxy badge
 * that cannot see `noProxy` shows the wrong thing.
 */
data class ProxyPool(
    val id: String,
    val name: String,
    val type: String,
    val proxyUrl: String,
    val isActive: Boolean,
    val testStatus: String,
    val latencyMs: Long,
    val lastError: String,
    val noProxy: String = "",
    val strictProxy: Boolean = false,
    val lastTestedAt: String = "",
    val boundConnectionCount: Int = 0,
) {
    companion object {
        fun from(body: JSONObject) = ProxyPool(
            id = body.optString("id", ""),
            name = body.optString("name", ""),
            type = body.optString("type", "http"),
            proxyUrl = body.optString("proxyUrl", ""),
            isActive = body.optBoolean("isActive", false),
            testStatus = body.optString("testStatus", "unknown"),
            latencyMs = body.optLong("latency", 0L),
            lastError = body.optString("lastError", ""),
            noProxy = body.optString("noProxy", ""),
            strictProxy = body.optBoolean("strictProxy", false),
            lastTestedAt = body.optString("lastTestedAt", ""),
            boundConnectionCount = body.optInt("boundConnectionCount", 0),
        )

        fun listFrom(arr: JSONArray): List<ProxyPool> = (0 until arr.length())
            .map { from(arr.getJSONObject(it)) }
    }
}

// ── Usage: client keys and their totals ───────────────────────────────
//
// The gateway's Usage page reads several shapes (routes.go:314-319). The
// ones a native screen renders are reproduced here as typed objects so it
// does not need to know the JSON.

/** Money and tokens, the two units a usage row is measured in. */
data class UsageTotals(
    val requests: Long = 0,
    val errors: Long = 0,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    val cost: Double = 0.0,
) {
    val tokens: Long get() = promptTokens + completionTokens

    /** Errors over requests as 0–100, or 0 when nothing was spent. */
    val errorPercent: Int
        get() = if (requests <= 0) 0 else ((errors * 100) / requests).toInt().coerceIn(0, 100)

    companion object {
        fun from(body: JSONObject): UsageTotals = UsageTotals(
            requests = body.optLong("requests", 0),
            errors = body.optLong("errors", 0),
            promptTokens = body.optLong("promptTokens", 0),
            completionTokens = body.optLong("completionTokens", 0),
            cachedTokens = body.optLong("cachedTokens", 0),
            cost = body.optDouble("cost", 0.0),
        )
    }
}

/**
 * One client key's usage over the window.
 *
 * [key] is the masked form the ledger stores, which is what a row shows —
 * the real secret never leaves the gateway. [deleted] marks a key that spent
 * and was then removed: its spend is still real, so the row stays, greyed
 * rather than dropped.
 */
data class UsageKeyRow(
    val id: String,
    val name: String,
    val key: String,
    val keyDisplay: String,
    val active: Boolean,
    val deleted: Boolean,
    val totals: UsageTotals,
    val lastUsed: String,
) {
    companion object {
        fun from(body: JSONObject): UsageKeyRow {
            val deleted = body.optString("name", "") == "Deleted key"
            return UsageKeyRow(
                id = body.optString("id", ""),
                name = body.optString("name", ""),
                key = body.optString("key", ""),
                keyDisplay = body.optString("keyDisplay", ""),
                active = when (val raw = body.opt("active")) {
                    is Boolean -> raw
                    is Number -> raw.toInt() == 1
                    else -> true
                },
                deleted = deleted,
                totals = UsageTotals.from(body),
                lastUsed = body.optString("lastUsed", ""),
            )
        }

        fun listFrom(arr: JSONArray?): List<UsageKeyRow> {
            arr ?: return emptyList()
            return (0 until arr.length()).map { from(arr.getJSONObject(it)) }
        }
    }
}

/**
 * The Usage page's per-key panel: every client key's spend over one window,
 * with the totals summed here.
 *
 * Totals are computed from the rows rather than read from the response's own
 * `totals`, because a row whose key was deleted after it spent still carries
 * spend the operator has to see — and the web sums those rows the same way.
 */
data class UsageByKey(
    val period: String,
    val rows: List<UsageKeyRow>,
    val totals: UsageTotals,
) {
    companion object {
        fun from(body: JSONObject): UsageByKey = UsageByKey(
            period = body.optString("period", ""),
            rows = UsageKeyRow.listFrom(body.optJSONArray("keys")),
            // `JSONObject` has no path syntax, so the nested totals object is
            // read as itself. A flat `totals.*` key would silently parse as 0
            // and the panel would show a correct list of rows over an empty
            // summary.
            totals = body.optJSONObject("totals")?.let { UsageTotals.from(it) } ?: UsageTotals(),
        )

        fun empty(period: String) = UsageByKey(period, emptyList(), UsageTotals())
    }
}

/**
 * The compression card's summary over one window, from
 * `GET /api/analytics/compression` (`internal/db/compression_analytics.go`,
 * `CompressionAnalyticsSummary`).
 *
 * This is the aggregate of the `savedTokens` the request-details rows already
 * show per row: the gateway does the aggregation over its own ledger, so the
 * card is one read rather than a second count the phone keeps.
 *
 * [period] is the window label the handler echoes back
 * (`summary.Period = win.Label(raw)`), kept verbatim so an empty window reads
 * as the window it is rather than as a card of zeroes — and so a window the
 * gateway quietly answered for a different period is visible as one.
 */
data class CompressionAnalytics(
    val period: String,
    val requests: Long,
    val tokensSaved: Long,
    val avgSavingsPct: Double,
    val avgDurationMs: Long,
    val skipped: Long,
    val estimatedUsdSaved: Double,
    val byModel: List<CompressionModelRow>,
) {
    /** True when the window holds no compression run at all. */
    val isEmpty: Boolean get() = requests == 0L

    companion object {
        fun from(body: JSONObject): CompressionAnalytics = CompressionAnalytics(
            period = body.optString("period", ""),
            requests = body.optLong("totalRequests", 0),
            tokensSaved = body.optLong("totalTokensSaved", 0),
            avgSavingsPct = body.optDouble("avgSavingsPct", 0.0),
            avgDurationMs = body.optLong("avgDurationMs", 0),
            skipped = body.optLong("totalSkipped", 0),
            // The receipts-based dollar figure the handler computes from its
            // own pricing; deriving one here would be a second estimate that
            // could disagree with the dashboard's.
            estimatedUsdSaved = body.optJSONObject("realUsage")
                ?.optDouble("estimatedUsdSaved", 0.0) ?: 0.0,
            byModel = modelRows(body.optJSONObject("byModel")),
        )

        /**
         * The per-model rows, ranked by the tokens each model saved.
         *
         * The gateway writes the breakdown as a map keyed by the model name
         * and caps it at 50 groups (`maxBreakdownGroups`), reporting what it
         * dropped in `truncatedModels`; the ranking here is the gateway's own
         * `ORDER BY saved DESC`, re-applied to the map because a JSON object
         * carries no order.
         */
        private fun modelRows(obj: JSONObject?): List<CompressionModelRow> {
            obj ?: return emptyList()
            return obj.keys().asSequence()
                .map { name ->
                    val row = obj.optJSONObject(name) ?: JSONObject()
                    CompressionModelRow(
                        model = name,
                        runs = row.optLong("count", 0),
                        tokensSaved = row.optLong("tokensSaved", 0),
                        avgSavingsPct = row.optDouble("avgSavingsPct", 0.0),
                    )
                }
                .sortedByDescending { it.tokensSaved }
                .toList()
        }
    }
}

/** One model's compression savings inside the window. */
data class CompressionModelRow(
    val model: String,
    val runs: Long,
    val tokensSaved: Long,
    val avgSavingsPct: Double,
)

// ── Model health ─────────────────────────────────────────────────────────

/**
 * The model-health loop's configuration, its audit log and its failure
 * counters, in one read.
 *
 * [failures] is keyed by the model id the loop tracks and carries the
 * consecutive-failure count it has reached, so a screen can show "2 of 3
 * failures" next to a model rather than only the switch that will act on it.
 */
data class ModelHealth(
    val enabled: Boolean,
    val audit: List<ModelHealthAuditEntry>,
    val failures: Map<String, Int>,
) {
    companion object {
        fun from(body: JSONObject): ModelHealth {
            val audit = mutableListOf<ModelHealthAuditEntry>()
            body.optJSONArray("audit")?.let { arr ->
                for (i in 0 until arr.length()) audit += ModelHealthAuditEntry.from(arr.getJSONObject(i))
            }
            val failures = mutableMapOf<String, Int>()
            body.optJSONObject("failures")?.let { obj ->
                obj.keys().forEach { key ->
                    // The gateway encodes the counter either as the count
                    // itself or as an object holding it; both are read, because
                    // the panel needs the number either way.
                    val value = obj.opt(key)
                    failures[key] = when (value) {
                        is Number -> value.toInt()
                        is JSONObject -> value.optInt("consecutiveFailures", value.optInt("count", 0))
                        else -> 0
                    }
                }
            }
            return ModelHealth(
                enabled = body.optJSONObject("config")?.optBoolean("enabled", false) ?: false,
                audit = audit,
                failures = failures,
            )
        }
    }
}

/** One line of what the model-health scheduler did: disable, re-enable, probe. */
data class ModelHealthAuditEntry(
    val action: String,
    val provider: String,
    val model: String,
    val reason: String,
    val at: String,
) {
    companion object {
        fun from(body: JSONObject): ModelHealthAuditEntry = ModelHealthAuditEntry(
            action = body.optString("action", ""),
            provider = body.optString("provider", ""),
            model = body.optString("model", ""),
            reason = body.optString("reason", ""),
            at = body.optString("at", body.optString("timestamp", "")),
        )
    }
}

// ── Resilience: model breakers ───────────────────────────────────────────

/**
 * One model's circuit-breaker snapshot, from `GET /api/model-breakers`.
 *
 * The gateway already sorts the list: cooling and disabled rows first, then the
 * healthy ones, with ties in the registry's own stable order. That order is
 * kept rather than re-sorted, because it answers the question an operator opens
 * the panel with - what is being held back right now - instead of burying it
 * under a long list of healthy entries.
 *
 * [retryAfterMs] is the wait until a cooling pair is retried. Zero means either
 * a closed pair or a disabled one, and the two are told apart by [state] rather
 * than by the timer: a disabled breaker does not come back on its own.
 */
data class ModelBreakerRow(
    val provider: String,
    val model: String,
    val state: String,
    val failures: Int,
    val cooldowns: Int,
    val retryAfterMs: Long,
) {
    /** The pair this row names, as the dashboard labels it. */
    val label: String get() = if (provider.isEmpty()) model else "$provider/$model"

    /** True when this row is refusing requests right now. */
    val isBlocking: Boolean
        get() = state.equals("cooling", ignoreCase = true) ||
            state.equals("disabled", ignoreCase = true)

    /** Seconds until the next probe, rounded up; 0 when there is no wait. */
    val retryAfterSeconds: Long
        get() = if (retryAfterMs <= 0) 0 else (retryAfterMs + 999) / 1000

    companion object {
        fun from(body: JSONObject): ModelBreakerRow = ModelBreakerRow(
            provider = body.optString("provider", ""),
            model = body.optString("model", ""),
            state = body.optString("state", ""),
            failures = body.optInt("failures", 0),
            cooldowns = body.optInt("cooldowns", 0),
            retryAfterMs = body.optLong("retryAfterMs", 0),
        )

        fun listFrom(arr: JSONArray?): List<ModelBreakerRow> {
            arr ?: return emptyList()
            return (0 until arr.length()).map { from(arr.getJSONObject(it)) }
        }
    }
}

// ── Database maintenance ───────────────────────────────────────────────

/**
 * The gateway's measurement of its own database file, written verbatim by
 * `repo.GetDatabaseStats` (internal/db/usage_retention.go).
 *
 * The two byte counts are the file as SQLite accounts it — allocated
 * pages, and the free pages a vacuum would return — so a phone whose
 * storage is full gets a number instead of a shrug. The row counts are
 * the two tables the usage pages read. On a Postgres gateway the sizing
 * block is skipped upstream and both sizes arrive as zero.
 */
data class DatabaseStats(
    val databaseSizeBytes: Long = 0,
    val reclaimableBytes: Long = 0,
    val requestDetailsCount: Int = 0,
    val usageHistoryCount: Int = 0,
    val usageHistoryOldestTimestamp: String = "",
    val usageHistoryNewestTimestamp: String = "",
) {
    companion object {
        fun from(body: JSONObject): DatabaseStats = DatabaseStats(
            databaseSizeBytes = body.optLong("databaseSizeBytes", 0),
            reclaimableBytes = body.optLong("reclaimableBytes", 0),
            requestDetailsCount = body.optInt("requestDetailsCount", 0),
            usageHistoryCount = body.optInt("usageHistoryCount", 0),
            usageHistoryOldestTimestamp = body.optString("usageHistoryOldestTimestamp", ""),
            usageHistoryNewestTimestamp = body.optString("usageHistoryNewestTimestamp", ""),
        )
    }
}

/**
 * What `POST /api/settings/database/vacuum` answers: the file as it stands
 * after the rewrite. `reclaimableBytes` is what free space remains — zero
 * on a healthy vacuum is the answer an operator wants.
 */
data class VacuumResult(
    val success: Boolean,
    val databaseSizeBytes: Long,
    val reclaimableBytes: Long,
) {
    companion object {
        fun from(body: JSONObject) = VacuumResult(
            success = body.optBoolean("success", false),
            databaseSizeBytes = body.optLong("databaseSizeBytes", 0),
            reclaimableBytes = body.optLong("reclaimableBytes", 0),
        )
    }
}

/**
 * What `POST /api/settings/database/prune` answers: the request-details rows
 * removed, split by the reason each went — the age window and the size window.
 * The split is the point: `pruned` alone cannot say whether the retention
 * policy is doing the work or the size cap is, and those are two different
 * operator conversations.
 */
data class PruneDetailsResult(
    val success: Boolean,
    val pruned: Int,
    val byAge: Int,
    val bySize: Int,
) {
    companion object {
        fun from(body: JSONObject) = PruneDetailsResult(
            success = body.optBoolean("success", false),
            pruned = body.optInt("pruned", 0),
            byAge = body.optInt("byAge", 0),
            bySize = body.optInt("bySize", 0),
        )
    }
}

/**
 * What `POST /api/settings/database/prune-usage` answers: the ledger rows
 * removed, and the token total carried into the per-key budgets they left
 * behind — a count without the carried figure would make a large prune
 * read as a small one.
 */
data class PruneUsageResult(
    val success: Boolean,
    val dryRun: Boolean,
    val pruned: Int,
    val carriedTokens: Long,
    val cutoff: String,
) {
    companion object {
        fun from(body: JSONObject) = PruneUsageResult(
            success = body.optBoolean("success", false),
            dryRun = body.optBoolean("dryRun", false),
            pruned = body.optInt("pruned", 0),
            carriedTokens = body.optLong("carriedTokens", 0),
            cutoff = body.optString("cutoff", ""),
        )
    }
}

/**
 * The credential vault's migration state, from `GET /api/vault/status`.
 *
 * [enabled] is the gateway's own flag: the vault is armed and wrapping every
 * data-encryption key it reads. [sealedCount] and [plaintextCount] are the
 * credential slots on each side of the migration — an operator who just set a
 * master key watches the plaintext count fall as rows are sealed on access,
 * and a plaintext count stuck above zero is the "a rotate is still owed"
 * signal the dashboard's Security panel shows.
 *
 * No field here is a secret. The route reports counts and a flag, never a key,
 * a ciphertext or anything derived from the master key — which is why this is
 * the one vault read the companion app makes at all.
 */
data class VaultStatus(
    val enabled: Boolean,
    val sealedCount: Int,
    val plaintextCount: Int,
) {
    /** True when the vault is armed and no credential slot is left plaintext. */
    val allSealed: Boolean get() = enabled && plaintextCount == 0

    companion object {
        fun from(body: JSONObject): VaultStatus = VaultStatus(
            enabled = body.optBoolean("enabled", false),
            sealedCount = body.optInt("sealedCount", 0),
            plaintextCount = body.optInt("plaintextCount", 0),
        )
    }
}

// ── Audit trail ─────────────────────────────────────────────────────────

/**
 * One audit row, as `GET /api/audit` writes it (`auditEntryJSON`,
 * `internal/handlers/dashboard/audit.go:280-302`).
 *
 * The field spellings are the gateway's own and several of them are
 * snake_case — `actor_type`, `actor_id`, `status_code`, `resource_type`,
 * `resource_id` — so a parser written from the camelCase house habit reads
 * empty strings for every one of them: the row would render with no actor, no
 * target and a zero status code, which is the whole content of an audit row.
 * `time` is the gateway's own RFC 3339 timestamp string, kept verbatim.
 */
data class AuditEntry(
    val id: String,
    val time: String,
    val action: String,
    val outcome: String,
    val severity: String,
    val actorType: String,
    val actorId: String,
    val clientIp: String,
    val method: String,
    val route: String,
    val statusCode: Int,
    val resourceType: String,
    val resourceId: String,
) {
    /**
     * Who did it, as the gateway names them: the actor id when it recorded
     * one (`local-cli`, a key id), else the actor type. Blank only when the
     * row names neither, and the render shows "-" rather than nothing.
     */
    val actor: String
        get() = when {
            actorId.isNotEmpty() -> actorId
            actorType.isNotEmpty() -> actorType
            else -> "-"
        }

    /**
     * What it was done to: the resource pair when the gateway recorded one,
     * else the route the request took. A mutating request always has a route,
     * so a row with no resource still names what it hit.
     */
    val target: String
        get() = when {
            resourceId.isNotEmpty() && resourceType.isNotEmpty() -> "$resourceType/$resourceId"
            resourceId.isNotEmpty() -> resourceId
            resourceType.isNotEmpty() -> resourceType
            route.isNotEmpty() -> route
            else -> "-"
        }

    companion object {
        fun from(body: JSONObject): AuditEntry = AuditEntry(
            id = body.optString("id", ""),
            time = body.optString("time", ""),
            action = body.optString("action", ""),
            outcome = body.optString("outcome", ""),
            severity = body.optString("severity", ""),
            actorType = body.optString("actor_type", ""),
            actorId = body.optString("actor_id", ""),
            clientIp = body.optString("client_ip", ""),
            method = body.optString("method", ""),
            route = body.optString("route", ""),
            statusCode = body.optInt("status_code", 0),
            resourceType = body.optString("resource_type", ""),
            resourceId = body.optString("resource_id", ""),
        )

        fun listFrom(arr: JSONArray?): List<AuditEntry> {
            arr ?: return emptyList()
            return (0 until arr.length()).map { from(arr.getJSONObject(it)) }
        }
    }
}

/**
 * One page of the audit log: the rows, and the cursor for the next page.
 *
 * The gateway emits `next_cursor` only when the page was full
 * (`len(rows) == limit`), so a present cursor is the gateway saying "there is
 * more", not a decoration: a screen shows it as the end when it is absent.
 */
data class AuditPage(
    val entries: List<AuditEntry>,
    val nextCursor: String?,
) {
    companion object {
        fun from(body: JSONObject): AuditPage = AuditPage(
            // Go marshals a nil slice as null, so the absent key and a null
            // value both mean "no rows on this page".
            entries = AuditEntry.listFrom(body.optJSONArray("entries")),
            nextCursor = body.optString("next_cursor").takeIf { it.isNotEmpty() },
        )

        fun empty() = AuditPage(emptyList(), null)
    }
}

/**
 * The recorder's own report, from `GET /api/audit/status`.
 *
 * [enabled] is the gateway's flag: a nil recorder answers
 * `stats.enabled=false`, which is the gateway saying auditing is off — never
 * a value this client invents. [retentionDays] is the configured sweep; 0
 * means none is configured, which is a state to display rather than to
 * parse as forever.
 */
data class AuditStatus(
    val enabled: Boolean,
    val retentionDays: Int,
    val written: Long,
) {
    companion object {
        fun from(body: JSONObject): AuditStatus = AuditStatus(
            enabled = body.optJSONObject("stats")?.optBoolean("enabled", false) ?: false,
            retentionDays = body.optInt("retention_days", 0),
            written = body.optJSONObject("stats")?.optLong("written", 0) ?: 0L,
        )
    }
}

/**
 * One CLI tool's status on the gateway's own host, from
 * `GET /api/cli-tools/all-statuses`.
 *
 * The gateway answers with a flat map of tool id to `{installed, version,
 * has9Router}`, or JSON null for a tool whose probe failed.
 * [installed] is null for that case: an unprobed tool is unknown rather than
 * uninstalled, and the row paints it grey instead of claiming a state the
 * gateway did not report. Go writes map keys in random order, so [listFrom]
 * sorts by id - the rows are otherwise shuffled on every read.
 */
data class CliToolStatus(
    val id: String,
    val installed: Boolean?,
    val version: String,
    val has9Router: Boolean,
) {
    companion object {
        fun listFrom(body: JSONObject): List<CliToolStatus> =
            body.keys().asSequence().map { id ->
                val obj = body.optJSONObject(id)
                CliToolStatus(
                    id = id,
                    installed = obj?.opt("installed") as? Boolean,
                    version = obj?.takeIf { !it.isNull("version") }
                        ?.optString("version", "").orEmpty(),
                    has9Router = obj?.optBoolean("has9Router", false) ?: false,
                )
            }.sortedBy { it.id }.toList()
    }
}

/** The page size the dashboard's own entries table pins. */
private const val CACHE_ENTRIES_LIMIT = 20

/**
 * One semantic-cache entry, from `GET /api/cache/entries`.
 *
 * The field names are the gateway's own (`semanticcache.EntryMeta`):
 * `hit_count` and `tokens_saved` are snake_case here while every other route
 * this client reads is camelCase, so a parser written from the house habit
 * reads zero for both - the two numbers that decide whether an entry is worth
 * its slot. `created_at`/`expires_at` stay strings the gateway formatted.
 *
 * A row carries `id` or `signature` - which one the store assigned varies -
 * so the delete target is [deleteKey], the one that is present. An entry
 * carrying neither is not deletable through the dashboard route, which takes
 * one of the two.
 */
data class CacheEntry(
    val id: String,
    val signature: String,
    val model: String,
    val hitCount: Long,
    val tokensSaved: Long,
    val createdAt: String,
    val expiresAt: String,
) {
    /** The value the delete route takes: the id, else the signature. */
    val deleteKey: String get() = id.ifEmpty { signature }

    /** The label an operator reads the row by: the signature, else the id. */
    val label: String get() = signature.ifEmpty { id }

    companion object {
        fun from(body: JSONObject): CacheEntry = CacheEntry(
            id = body.optString("id", ""),
            signature = body.optString("signature", ""),
            model = body.optString("model", ""),
            hitCount = body.optLong("hit_count", 0),
            tokensSaved = body.optLong("tokens_saved", 0),
            createdAt = body.optString("created_at", ""),
            expiresAt = body.optString("expires_at", ""),
        )

        fun listFrom(arr: JSONArray?): List<CacheEntry> {
            arr ?: return emptyList()
            return (0 until arr.length()).map { from(arr.getJSONObject(it)) }
        }
    }
}

/**
 * One page of the entry list, with the pagination header the dashboard shows.
 *
 * [totalPages] is floored at 1: the gateway already floors its own
 * `ceil(total/limit)`, but a page read without the `pagination` object (an
 * older gateway, a proxy rewriting the body) would otherwise render "page 1
 * of 0" - the honest reading of zero entries is still page one of one.
 */
data class CacheEntriesPage(
    val entries: List<CacheEntry>,
    val page: Int,
    val limit: Int,
    val total: Int,
    val totalPages: Int,
) {
    /** The tokens this page's entries have saved, for the card's header. */
    val tokensSaved: Long get() = entries.sumOf { it.tokensSaved }

    companion object {
        fun from(body: JSONObject): CacheEntriesPage {
            // optJSONObject answers null, not JSONObject.NULL, for the key's
            // absence - an unwrapped platform type would NPE the whole card
            // on a gateway or proxy that rewrites the body without it.
            val pagination = body.optJSONObject("pagination") ?: JSONObject()
            return CacheEntriesPage(
                entries = CacheEntry.listFrom(body.optJSONArray("entries")),
                page = pagination.optInt("page", 1),
                limit = pagination.optInt("limit", CACHE_ENTRIES_LIMIT),
                total = pagination.optInt("total", 0),
                totalPages = pagination.optInt("totalPages", 0).coerceAtLeast(1),
            )
        }

        fun empty() = CacheEntriesPage(emptyList(), 1, CACHE_ENTRIES_LIMIT, 0, 1)
    }
}

/**
 * The `PUT /api/keys/{id}` body for editing one key's token ceiling.
 *
 * The gateway's write is a partial merge per field
 * (`internal/handlers/dashboard/apikeys_policy.go`), so this body must name
 * only the field the operator opened the dialog to change. [limitTokens] of 0
 * is the "disable this axis" value the dashboard sends when the field is
 * blanked, so it is sent as it is rather than dropped as falsy.
 */
internal fun budgetBody(limitTokens: Long): JSONObject =
    JSONObject().put("limitTokens", limitTokens)

/**
 * The `POST /api/cache/semantic/invalidate` body, or null when both filters
 * are blank.
 *
 * The gateway answers 400 for a body with neither `model` nor `prefix`
 * (`cache.go` HandleInvalidateSemanticCache), so the app refuses the same
 * body locally rather than sending a request that can only fail. Both keys
 * are trimmed: the gateway trims them too, and an all-whitespace model would
 * pass a naive `isNotEmpty` check here and the gateway's own 400.
 */
internal fun invalidateBody(model: String, prefix: String): JSONObject? {
    val m = model.trim()
    val p = prefix.trim()
    if (m.isEmpty() && p.isEmpty()) return null
    return JSONObject().apply {
        if (m.isNotEmpty()) put("model", m)
        if (p.isNotEmpty()) put("prefix", p)
    }
}

/**
 * The `PUT /api/models/alias` body, or null when either half is blank.
 *
 * The gateway answers 400 for a body missing `model` or `alias`
 * (`models.go` HandleSetModelAlias), so the app refuses the same body here
 * rather than spend a round trip on a request that can only fail. Both are
 * trimmed: the alias is the gateway's own KV key, so an all-whitespace
 * alias would store a mapping no client can ever name, and the gateway's
 * emptiness check would catch it one round trip later.
 */
internal fun setAliasBody(model: String, alias: String): JSONObject? {
    val m = model.trim()
    val a = alias.trim()
    if (m.isEmpty() || a.isEmpty()) return null
    return JSONObject().put("model", m).put("alias", a)
}

/**
 * The `DELETE /api/models/alias` URL for one alias, percent-encoded.
 *
 * The gateway reads the alias off the query (`models.go`
 * HandleDeleteModelAlias), so an alias carrying `?`, `&` or `=` would end
 * the query at the first one and delete a different key - or none. Built
 * here rather than at the call site for the same reason as [invalidateBody]:
 * the encoding is the part that is easy to forget and silent when missed.
 */
internal fun deleteAliasUrl(alias: String): String =
    DashboardApi.PATH_MODEL_ALIAS + "?alias=" + DashboardApi.urlEnc(alias.trim())
