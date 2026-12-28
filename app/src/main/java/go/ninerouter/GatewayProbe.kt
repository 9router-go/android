package go.ninerouter.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * The gateway's own public `health` route, asked as a suspending call.
 *
 * Every "is this gateway ready?" verdict in the app is this question, and the
 * answer has one requirement the earlier copies of it did not share: it must
 * not be asked from the caller's thread. `HttpURLConnection` blocks, and a
 * caller inside a `lifecycleScope.launch` is on the main thread, where Android
 * throws `NetworkOnMainThreadException` instead of letting the request through.
 * The exception was caught, read as "no answer", and a readiness wait never got
 * past its own budget: the operator pressed a button on a gateway that was up
 * and answering, waited out the full 20 s, and was told it did not come up. The
 * gateway was fine the whole time; the probe was never allowed to reach it.
 *
 * A swallow-and-retry is not the fix, because the swallow is invisible: a probe
 * that fails by exception and a probe that fails because the socket is closed
 * are the same `false`. Moving the call to [Dispatchers.IO] here is what makes
 * the `false` mean what every caller already documents it to mean.
 */
internal object GatewayProbe {

    /**
     * The readiness verdict, with its reason.
     *
     * The boolean forms ([answers], [answersBlocking]) collapse every
     * no-answer into one bit, and a bare `Int?` collapses every
     * no-answer into one null: a closed port (a `ConnectException` naming
     * the refusal) and a socket that accepted and never answered (a
     * `SocketTimeoutException` naming the timeout) are the same answer, and
     * the throwable that separates them only ever reached the log. A
     * dashboard error view and the Settings database stop/start gate cannot
     * tell connect-refused from a 500 from a timeout, and those are three
     * failures an operator fixes differently. The sealed form carries the
     * reason to the caller instead.
     */
    sealed interface ProbeResult {
        /** The gateway answered `health` with 200. */
        data object Up : ProbeResult

        /**
         * The gateway answered `health` with [code] — a booted process, not
         * a ready one (a failed dependency answers 500).
         */
        data class Refused(val code: Int) : ProbeResult

        /**
         * No answer at all, and [reason] says which: the refusal a closed
         * port gives, the timeout a wedged one gives. The throwable is no
         * longer the only record of which false it was.
         */
        data class Unanswered(val reason: String) : ProbeResult
    }

    /** The per-attempt budget: a local socket either answers at once or is not there. */
    private const val CONNECT_TIMEOUT_MS = 500
    private const val READ_TIMEOUT_MS = 500

    /**
     * The readiness verdict for the caller: [ProbeResult.Up] for a 200,
     * [ProbeResult.Refused] for the code a booted gateway answered with,
     * [ProbeResult.Unanswered] with a reason naming the failure for every
     * other no-answer.
     *
     * [answers] reduces this to "is it up", which is the readiness
     * question — but a gateway answering 500 (a booted process with a
     * failed dependency) and a closed port are not the same thing to the
     * operator, and a boolean cannot say which false it was.
     */
    suspend fun probe(
        context: Context,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    ): ProbeResult = withContext(dispatcher) { probeBlocking(context) }

    /** True when the gateway answers `health` with 200. */
    suspend fun answers(
        context: Context,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    ): Boolean = probe(context, dispatcher) == ProbeResult.Up

    /**
     * The same question for a caller that is already on a worker thread.
     *
     * Kept for the two places that own their own thread rather than a
     * coroutine: the dashboard's listener wait and the service's shutdown
     * request. Reaching for a dispatcher there would add a hop to an answer
     * that is already off the main thread.
     */
    fun answersBlocking(context: Context): Boolean = probeBlocking(context) == ProbeResult.Up

    /**
     * The sealed verdict, for callers that already run on a worker thread
     * and want the reason beside the bit.
     */
    fun probeBlocking(context: Context): ProbeResult {
        var conn: HttpURLConnection? = null
        // Hoisted out of the try so the catch can name the URL it was dialling:
        // a `val` declared inside the try is not in scope where the catch runs.
        var base = ""
        return try {
            base = GatewayLaunch.baseUrl(context)
            conn = (URL(base + "health").openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
            }
            val code = conn.responseCode
            if (code == 200) ProbeResult.Up else ProbeResult.Refused(code)
        } catch (e: Exception) {
            // The reason travels with the verdict now: the log line is not a
            // caller. No-op before AppLog.install: a probe runs early enough
            // to precede it.
            AppLog.w("GatewayProbe", "health probe of $base threw", e)
            ProbeResult.Unanswered("${e.javaClass.simpleName}: ${e.message}")
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * The status code the gateway answered `health` with, or null when it
     * gave no answer at all: a closed port, or a probe that threw.
     *
     * A thin view over [probeBlocking] — one HTTP implementation, and the
     * code-only callers (the dashboard's readiness wait) keep their contract.
     */
    fun statusBlocking(context: Context): Int? = when (val r = probeBlocking(context)) {
        is ProbeResult.Up -> 200
        is ProbeResult.Refused -> r.code
        is ProbeResult.Unanswered -> null
    }
}
