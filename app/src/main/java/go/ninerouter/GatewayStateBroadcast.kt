package go.ninerouter.app

import java.util.concurrent.CopyOnWriteArrayList

/**
 * The gateway's process-level state transitions, announced as they happen.
 *
 * The only way a new control surface — a quick-settings tile, a widget, a
 * notification — could follow the gateway was polling [InstanceRegistry] from
 * its own lifecycle, and nothing announced a transition, so a tile and the
 * service could disagree for a whole poll interval. [GatewayService] owns the
 * exact transition points (the start's registration, the stop's release, the
 * waiter's exit branch) and announces each one here as it happens; a surface
 * subscribes and follows without polling.
 *
 * Announcements come off the service's command and waiter threads, never a
 * lock the service holds: a listener is called outside any service state, and
 * its throwable is contained — one misbehaving tile must not take the gateway
 * down with it. Listeners are therefore free to post to their own thread.
 */
object GatewayStateBroadcast {

    /** The states a control surface can follow. */
    enum class GatewayState {
        /** The gateway child is registered and running. */
        RUNNING,

        /** The gateway child is gone — stopped by command or by its own exit. */
        STOPPED,

        /** The child is being replaced: a restart is in flight. */
        RESTARTING,
    }

    /** One state change. Called on the announcing thread; keep it cheap. */
    fun interface Listener {
        fun onGatewayState(state: GatewayState)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /**
     * Announces [state] to every listener. Called by [GatewayService] at its
     * transition points; a listener that throws is logged and skipped, so one
     * surface's bug cannot cost another its announcement — nor the service its
     * transition.
     */
    internal fun announce(state: GatewayState) {
        listeners.forEach { listener ->
            runCatching { listener.onGatewayState(state) }
                .onFailure { AppLog.w("GatewayState", "state listener threw on $state", it) }
        }
    }
}