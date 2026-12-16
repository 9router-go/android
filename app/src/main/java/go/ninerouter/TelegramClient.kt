package go.ninerouter.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Sends a sold gateway to its buyer over Telegram.
 *
 * Telegram rather than a share sheet, because what a sale produces is a
 * credential plus a backup, and a share sheet hands both to whichever app the
 * operator picks by accident. A bot in a chat with the buyer is the delivery
 * that can be verified: the message either arrives or the send reports it did
 * not, and the operator sees which before the buyer does.
 *
 * The token and chat id are the operator's own, entered once in Settings and
 * held in the app's private preferences. Nothing here talks to a 9router
 * server: `api.telegram.org` receives exactly what this class is asked to
 * send, which is a document the operator chose and the caption they wrote.
 */
class TelegramClient(private val prefs: TelegramPrefs) {

    /**
     * Runs the call off the main thread and returns the body.
     *
     * Its own client rather than [ApiClient]'s: this talks to Telegram, which
     * has no gateway token to send and no dashboard base to be relative to.
     */
    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { resp ->
            resp.body?.string().orEmpty()
        }
    }

    /**
     * OkHttp's own budgets, sized for what this client actually sends: a
     * backup document is a large body to write over a phone's connection and
     * Telegram's answer can be slow under load.
     *
     * The defaults (a 10s read and write budget, no whole-call limit) abandon
     * a send whose body is still streaming or whose answer has not landed in
     * 10 seconds — an abandoned send is reported as a plain failure over a
     * message Telegram may still deliver, so the budgets have to outlive a
     * real upload rather than the API's convenient defaults.
     */
    private val client = OkHttpClient.Builder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /**
     * Sends [file] with [caption] to the configured chat.
     *
     * The failure is reported rather than swallowed: a sale whose backup never
     * arrived looks identical to a successful one until the buyer opens it, and
     * by then the operator has moved on. [Result] names which of the two
     * halves failed — an unconfigured bot is a Settings problem, a rejected
     * send is a token or chat-id problem — because the two have different fixes.
     */
    suspend fun sendDocument(file: File, caption: String): Result {
        // The Bot API enforces its 50 MB document ceiling server-side, after
        // the whole body has been sent, so an over-ceiling backup costs a full
        // upload over the phone's connection and is then refused anyway. The
        // ceiling is checked here, where the refusal costs nothing.
        if (file.length() > MAX_DOCUMENT_BYTES) {
            return Result.Rejected(
                "Document is ${humanBytes(file.length())}; the Bot API takes 50 MB at most",
            )
        }
        return withRequest {
            val request = Request.Builder()
                .url("$baseUrl${prefs.token}/sendDocument")
                .post(
                    MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("chat_id", prefs.chatId)
                        .addFormDataPart("caption", caption)
                        .addFormDataPart(
                            "document",
                            file.name,
                            file.asRequestBody("application/zip".toMediaType()),
                        )
                        .build(),
                )
                .build()
            execute(request)
        }
    }

    /** Sends a text-only message, for a credential that has no file attached. */
    suspend fun sendMessage(text: String): Result = withRequest {
        val body = JSONObject().apply {
            put("chat_id", prefs.chatId)
            // `parse_mode` is HTML, so the message body must carry HTML
            // entities: Telegram answers 400 "can't parse entities" on a raw
            // `<`, `>` or `&`, and a sale URL's query string always carries the
            // `&`. A refused send costs the buyer the credential for a body
            // that was right in every other respect.
            put("text", telegramHtmlEscape(text))
            put("parse_mode", "HTML")
        }
        val payload: okhttp3.RequestBody =
            body.toString().toRequestBody(MEDIA_JSON)
        val request = Request.Builder()
            .url("$baseUrl${prefs.token}/sendMessage")
            .post(payload)
            .build()
        execute(request)
    }

    /**
     * Checks that the token and chat id actually work, before a sale depends on
     * them.
     *
     * `getMe` answers with the bot's own identity, which is the cheapest proof
     * the token is live — and it does not touch the chat, so a wrong chat id
     * still passes here and is caught by the first real send. That split is
     * deliberate: the Settings row reports "bot connected", which is what the
     * token question asks, and a failed send reports the chat problem at the
     * moment it matters.
     *
     * A dropped connection is retried once, because the read is idempotent:
     * one phone moving between cells must not leave the row reporting a live
     * bot token as broken.
     */
    suspend fun verify(): Result = withRequest {
        val request = Request.Builder().url("$baseUrl${prefs.token}/getMe").get().build()
        try {
            execute(request)
        } catch (e: IOException) {
            execute(request)
        }
    }

    private suspend fun withRequest(block: suspend () -> String): Result {
        if (!prefs.isConfigured) return Result.NotConfigured
        return try {
            // The Bot API answers JSON; what sits in front of it does not. An
            // HTML error page from a CDN or a captive portal, and the empty
            // body of a connection cut mid-answer, both make `JSONObject`
            // throw a `JSONException` — a RuntimeException the `IOException`
            // catch below never sees, so a send that simply had not happened
            // escaped the coroutine as a crash. An answer that is not the JSON
            // the call promises is a refusal the operator can read, so it is
            // reported with what the server actually answered.
            val body = block()
            val json = runCatching { JSONObject(body) }.getOrNull()
                ?: return Result.Rejected(
                    body.take(200).ifBlank { "Telegram answered with an empty body" },
                )
            if (json.optBoolean("ok")) Result.Sent else Result.Rejected(json.optString("description", ""))
        } catch (e: IOException) {
            Result.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    sealed class Result {
        data object Sent : Result()
        data object NotConfigured : Result()
        data class Rejected(val reason: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    companion object {
        /**
         * The budget for one whole Telegram call.
         *
         * A backup document is the largest body a sale produces, and the send
         * that carries it is one call: a write that may take minutes on a
         * phone's connection, plus the time Telegram spends accepting it. The
         * default client sets no whole-call limit, so nothing here invents a
         * cancellation of its own — the bound exists so an actually hung call
         * ends and is reported as a timeout rather than held forever.
         */
        private const val CALL_TIMEOUT_SECONDS = 300L

        /**
         * The budget for one stalled socket write.
         *
         * Streaming a multipart body writes in bursts; a 10-second default
         * fires on a stalled mobile link mid-upload and abandons the send
         * over a backup Telegram never received. Sized to outlive one stalled
         * segment of a large upload, not the whole transfer.
         */
        private const val WRITE_TIMEOUT_SECONDS = 60L

        /**
         * The budget for Telegram's answer.
         *
         * The Bot API does not answer a document send instantly — it accepts,
         * processes and files it — and the 10-second default aborts a large
         * send whose answer is merely slow, reporting a failure over a
         * message that still reached the buyer.
         */
        private const val READ_TIMEOUT_SECONDS = 60L

        /**
         * The production endpoint. Tests point this at a local server so no
         * message ever leaves the device under test.
         */
        @JvmStatic
        var baseUrl: String = "https://api.telegram.org/bot"

        /**
         * The Bot API's ceiling on a document upload, bytes. Anything larger
         * is refused by Telegram after the whole body has been sent, so the
         * check that saves the upload lives on this side.
         */
        private const val MAX_DOCUMENT_BYTES = 50L * 1024 * 1024
    }
}

/** The same JSON media type the gateway client sends. */
private val MEDIA_JSON = "application/json; charset=utf-8".toMediaType()

/**
 * Escapes a message body for Telegram's `parse_mode: "HTML"`.
 *
 * The Bot API whitelists its tags and rejects any `<`, `>` or `&` that is not
 * one of them, so a body that arrives raw answers 400 "can't parse entities"
 * — the message never reaches the buyer. `&` is escaped first: escaping it
 * last would escape the ampersands this function itself introduces. Nothing
 * else is touched, because a sale message is the operator's own prose and
 * Telegram's whitelist covers what it formats.
 */
internal fun telegramHtmlEscape(text: String): String =
    text.replace("&", "&" + "amp;").replace("<", "&" + "lt;").replace(">", "&" + "gt;")

/** The bot's token and the chat it delivers to. */
class TelegramPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("telegram", Context.MODE_PRIVATE)

    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TOKEN, value.trim()).apply()

    var chatId: String
        get() = prefs.getString(KEY_CHAT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CHAT, value.trim()).apply()

    val isConfigured: Boolean get() = token.isNotEmpty() && chatId.isNotEmpty()

    private companion object {
        const val KEY_TOKEN = "bot_token"
        const val KEY_CHAT = "chat_id"
    }
}
