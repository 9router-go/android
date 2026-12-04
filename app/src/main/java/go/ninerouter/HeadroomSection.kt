package go.ninerouter.app

import org.json.JSONObject

/**
 * The headroom proxy's own status, as the gateway reports it.
 *
 * The gateway answers `GET /api/headroom/status` with the map
 * `headroom.GetHeadroomStatus` builds (`internal/headroom/detect.go`), plus the
 * three keys the handler adds around it: `url` (the configured proxy URL),
 * `managedPid` (null when no proxy is running), and `engine`.
 *
 * Two of those keys decide what the operator can do, and they are read rather
 * than inferred here because the gateway owns both:
 *
 *  - `canStart` is `installed && localUrl`. The gateway answers
 *    `EXTERNAL_PROXY` to a start on a non-loopback URL, because a proxy it
 *    cannot supervise is one the operator has to start themselves - so a Start
 *    button left enabled on that state is a button that always fails.
 *  - `running` comes from a probe of the proxy's own URL, while `managedPid`
 *    is the pid file this gateway wrote. They answer different questions - "is
 *    something listening" against "is the thing I started still alive" - so
 *    the row shows the pid only when the gateway has one.
 *
 * Everything is defaulted to the off state rather than throwing: a body from a
 * gateway that predates a field must read as "not installed, not running", not
 * as a crash on the Home screen.
 */
internal data class HeadroomStatus(
    val installed: Boolean,
    val running: Boolean,
    val canStart: Boolean,
    val version: String?,
    val pid: Int?,
    val url: String,
) {
    companion object {
        /** Reads the status body the gateway writes. */
        fun from(body: JSONObject): HeadroomStatus = HeadroomStatus(
            installed = body.optBoolean("installed", false),
            running = body.optBoolean("running", false),
            // Derived rather than read as a bare false for a body that predates
            // the flag, so the Start button still answers.
            canStart = body.optBoolean(
                "canStart",
                body.optBoolean("installed", false) && body.optBoolean("localUrl", false),
            ),
            // Both keys are null, not absent, when the gateway has no value
            // for them (strOrNil writes `null`), and Android's `optString`
            // renders an explicit null as the four-letter string - so the opt
            // is typed rather than read as a string.
            version = body.opt("version") as? String,
            // The handler writes `null` for no pid and an int otherwise, so the
            // opt is typed: a string here is not a pid.
            pid = (body.opt("managedPid") as? Number)?.toInt(),
            url = body.opt("url") as? String ?: "",
        )

        /** The one-line state, from the two facts the gateway reports. */
        fun stateOf(status: HeadroomStatus): HeadroomState = when {
            status.running -> HeadroomState.RUNNING
            status.installed -> HeadroomState.STOPPED
            else -> HeadroomState.NOT_INSTALLED
        }
    }
}

/** What the proxy is doing, as the status row states it. */
internal enum class HeadroomState {
    RUNNING,
    STOPPED,
    NOT_INSTALLED,
}

/**
 * The tail of the headroom install log, from the `log=1` answer.
 *
 * The gateway writes `{"log": <last 15 lines of install.log>}` for that query
 * and an extras catalogue without it, so the field name is the contract - a
 * response whose `log` is missing is a gateway that answered the catalogue,
 * which reads as "no log yet" rather than as an error.
 */
internal fun installLogOf(body: JSONObject): String =
    (body.opt("log") as? String ?: "").trim()