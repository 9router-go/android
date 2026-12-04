package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The headroom routes this app calls, pinned to what the gateway registers.
 *
 * Pure string assertions on purpose: these are the paths a native screen builds,
 * and the failure they catch is a route that 404s on a gateway that is running
 * perfectly. The three process controls are one route prefix and one segment
 * each (`internal/handlers/router.go` registers `/api/headroom/{start,stop,
 * restart}`, `/api/headroom/status` and `/api/headroom/extras` under both the
 * bare and the `/api` prefix), and the log read is the extras route with the
 * query that switches it from the extras catalogue to the install log -
 * `HandleHeadroomExtras` answers `{"log": ...}` only when `log=1`.
 *
 * No network here: the strings are the whole claim.
 */
class HeadroomApiTest {

    @Test
    fun `each headroom verb builds its own route`() {
        assertEquals("/api/headroom/start", DashboardApi.headroomPath(HeadroomAction.START))
        assertEquals("/api/headroom/stop", DashboardApi.headroomPath(HeadroomAction.STOP))
        assertEquals("/api/headroom/restart", DashboardApi.headroomPath(HeadroomAction.RESTART))
    }

    /**
     * The status read is its own route, not the extras route.
     *
     * The two answer different things and both are on this card: one is the
     * process state, the other the install log's tail, so a call that reached
     * for the wrong one would paint a catalogue onto a status row.
     */
    @Test
    fun `the status route is separate from the extras route`() {
        assertEquals("/api/headroom/status", DashboardApi.HEADROOM_STATUS)
        assertTrue(
            "the status read must not read the extras catalogue",
            DashboardApi.HEADROOM_STATUS != DashboardApi.HEADROOM_LOG,
        )
    }

    /**
     * `log=1` is the whole switch on the extras route.
     *
     * `HandleHeadroomExtras` answers the extras catalogue for a query-less GET
     * and `{"log": <install.log tail>}` for `log=1`. A path without the query
     * is not a shorter spelling of the same call - it is the other answer.
     */
    @Test
    fun `the log read carries the parameter that switches the answer`() {
        assertEquals("/api/headroom/extras?log=1", DashboardApi.HEADROOM_LOG)
    }
}