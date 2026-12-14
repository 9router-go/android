package go.ninerouter.app

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The restart delivery when the service is already gone.
 *
 * `GatewayService.restart` ran `context.startService` with no guard, unlike
 * its companion `stop`. If the child exited between the caller's
 * `GatewayService.isRunning` check and the call, the service is gone — and a
 * backgrounded app may not start it, so `startService` throws
 * IllegalStateException straight into the activity that asked for the restart.
 *
 * A backgrounded app is simulated here with a context that refuses
 * `startService` the way the platform refuses it; Robolectric's own shadows do
 * not enforce the background-start restriction.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayRestartDeliveryTest {

    /** A context standing in for a backgrounded app: `startService` is refused. */
    private class BackgroundedContext(base: Context) : ContextWrapper(base) {
        val foregroundActions = mutableListOf<String?>()
        override fun startService(service: Intent): ComponentName? =
            throw IllegalStateException("Not allowed to start service Intent")
        override fun startForegroundService(service: Intent): ComponentName? {
            foregroundActions += service.action
            return ComponentName(this, GatewayService::class.java)
        }
    }

    @Test
    fun `restart from a backgrounded app with no service running still queues ACTION_RESTART`() {
        val context = BackgroundedContext(RuntimeEnvironment.getApplication())
        GatewayService.restart(context)
        assertEquals(listOf(GatewayService.ACTION_RESTART), context.foregroundActions)
    }
}