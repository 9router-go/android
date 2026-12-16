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

    /** The per-attempt budget: a local socket either answers at once or is not there. */
    private const val CONNECT_TIMEOUT_MS = 500
    private const val READ_TIMEOUT_MS = 500

    /**
     * The status code the gateway answered `health` with, or null when it
     * gave no answer at all: a closed port, or a probe that threw.
     *
     * [answers] reduces this to "is it 200", which is the readiness
     * question — but a gateway answering 500 (a booted process with a
     * failed dependency) and a closed port are not the same thing to the
     * operator, and a boolean cannot say which false it was.
     */
    suspend fun status(
        context: Context,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    ): Int? = withContext(dispatcher) { statusBlocking(context) }

    /** True when the gateway answers `health` with 200. */
    suspend fun answers(
        context: Context,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    ): Boolean = status(context, dispatcher) == 200

    /**
     * The same question for a caller that is already on a worker thread.
     *
     * Kept for the two places that own their own thread rather than a
     * coroutine: the dashboard's listener wait and the service's shutdown
     * request. Reaching for a dispatcher there would add a hop to an answer
     * that is already off the main thread.
     */
    fun answersBlocking(context: Context): Boolean = statusBlocking(context) == 200

    fun statusBlocking(context: Context): Int? {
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
            conn.responseCode
        } catch (e: Exception) {
            // The verdict is `false` either way — the throwable is the only
            // thing that says which false it was. A dashboard waiter that
            // burned its 20 s budget used to leave no line about this catch
            // anywhere, which is the one diagnosis its log promised. No-op
            // before AppLog.install: a probe runs early enough to precede it.
            AppLog.w("GatewayProbe", "health probe of $base threw", e)
            null
        } finally {
            conn?.disconnect()
        }
    }
}
