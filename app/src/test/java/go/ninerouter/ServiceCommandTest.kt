package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The sequencing [GatewayService] applies to the start, stop, restart and
 * destroy commands.
 *
 * The race this covers ran on the device, not on the JVM: a stop (or
 * onDestroy) that arrived while a restart was in flight addressed the child the
 * restart had already torn down, and its `stopSelf()` then took the service down
 * before - or just after - the restart's replacement existed. The operator asked
 * for a restart and the gateway stopped itself one command later. Producing
 * that on a JVM would need a real child process, a real `stopSelf()` and a
 * foreground service, so the *decision* - given the command running and the
 * command arriving, what happens - is [planCommand], and the effects stay with
 * the device-only caller in `GatewayService`. This asserts the decision, the way
 * [ExecFallbackTest] asserts `execFallback`.
 *
 * START is here for the same reason: a start that ran on the main thread
 * straight from `onStartCommand`'s else branch could land inside an in-flight
 * restart and put a second child on the same port, or beside a stop and build
 * the child the stop was removing.
 */
class ServiceCommandTest {

    /** The state the service is in with [command] running and nothing queued. */
    private fun running(command: ServiceCommand) = CommandState(command)

    /**
     * The commands the service executes for [incoming], in order.
     *
     * This walks the loop `GatewayService.runCommand` runs: submit each command
     * to [planCommand], then run what is running and hand over to what it
     * queued. An entry in the result is a command that reached
     * `executeCommand`, so a command that is absent was dropped by the decision.
     */
    private fun executed(vararg incoming: ServiceCommand): List<ServiceCommand> {
        var state = CommandState()
        val order = mutableListOf<ServiceCommand>()

        fun drain() {
            while (true) {
                val current = state.running ?: return
                order += current
                state = commandFinished(state)
            }
        }

        for (command in incoming) {
            state = planCommand(state, command).state
        }
        drain()
        return order
    }

    @Test
    fun `an idle path runs the first command immediately`() {
        val decision = planCommand(CommandState(), ServiceCommand.STOP)
        assertEquals(CommandPlan.RUN, decision.plan)
        assertEquals(CommandState(ServiceCommand.STOP), decision.state)
    }

    @Test
    fun `a stop during a restart is queued, not dropped`() {
        val decision = planCommand(running(ServiceCommand.RESTART), ServiceCommand.STOP)
        assertEquals(CommandPlan.QUEUED, decision.plan)
        assertEquals(ServiceCommand.STOP, decision.state.queued)
        assertEquals(ServiceCommand.RESTART, decision.state.running)
    }

    @Test
    fun `a stop during a restart is applied to the child the restart starts`() {
        // The restart runs first; when it finishes it hands over to the stop,
        // and that stop reads the registry the restart just populated. The old
        // behaviour ran both at once, so the stop drained the child the restart
        // had already replaced and the gateway ended up down one command after
        // the operator asked for it.
        assertEquals(
            listOf(ServiceCommand.RESTART, ServiceCommand.STOP),
            executed(ServiceCommand.RESTART, ServiceCommand.STOP),
        )
    }

    @Test
    fun `a restart during a stop does not resurrect`() {
        val decision = planCommand(running(ServiceCommand.STOP), ServiceCommand.RESTART)
        assertEquals(CommandPlan.DROPPED, decision.plan)
        assertEquals(
            listOf(ServiceCommand.STOP),
            executed(ServiceCommand.STOP, ServiceCommand.RESTART),
        )
    }

    @Test
    fun `a restart behind a running restart is dropped`() {
        // One Set issues two restarts on purpose. The one in flight already
        // reads the configuration as it stands, so a queued duplicate would
        // only restart the same values again.
        val decision = planCommand(running(ServiceCommand.RESTART), ServiceCommand.RESTART)
        assertEquals(CommandPlan.DROPPED, decision.plan)
        assertEquals(
            listOf(ServiceCommand.RESTART),
            executed(ServiceCommand.RESTART, ServiceCommand.RESTART),
        )
    }

    @Test
    fun `a start on an idle path runs immediately`() {
        val decision = planCommand(CommandState(), ServiceCommand.START)
        assertEquals(CommandPlan.RUN, decision.plan)
        assertEquals(CommandState(ServiceCommand.START), decision.state)
    }

    @Test
    fun `a start during a restart is queued, not dropped`() {
        val decision = planCommand(running(ServiceCommand.RESTART), ServiceCommand.START)
        assertEquals(CommandPlan.QUEUED, decision.plan)
        assertEquals(ServiceCommand.START, decision.state.queued)
        assertEquals(ServiceCommand.RESTART, decision.state.running)
    }

    @Test
    fun `a start during a restart is applied to the child the restart starts`() {
        // The start's own startGateway runs after the restart replaces the
        // child, so it reads the registry the restart just populated instead
        // of launching a second child beside the one still draining.
        assertEquals(
            listOf(ServiceCommand.RESTART, ServiceCommand.START),
            executed(ServiceCommand.RESTART, ServiceCommand.START),
        )
    }

    @Test
    fun `a start during a stop does not resurrect`() {
        val decision = planCommand(running(ServiceCommand.STOP), ServiceCommand.START)
        assertEquals(CommandPlan.DROPPED, decision.plan)
        assertEquals(
            listOf(ServiceCommand.STOP),
            executed(ServiceCommand.STOP, ServiceCommand.START),
        )
    }

    @Test
    fun `a start never replaces a queued command`() {
        // A stop is already waiting for the running restart; a start behind it
        // would apply to a child the stop then removes anyway.
        val state = planCommand(running(ServiceCommand.RESTART), ServiceCommand.STOP).state
        val decision = planCommand(state, ServiceCommand.START)
        assertEquals(CommandPlan.DROPPED, decision.plan)
        assertEquals(ServiceCommand.STOP, decision.state.queued)
        assertEquals(ServiceCommand.RESTART, decision.state.running)
    }

    @Test
    fun `a stop replaces a queued start`() {
        // A start is already waiting for the running restart; the stop must
        // take its slot, because the stop removes the child the restart
        // produces and a queued start would only re-arm it behind that stop.
        val state = planCommand(running(ServiceCommand.RESTART), ServiceCommand.START).state
        val decision = planCommand(state, ServiceCommand.STOP)
        assertEquals(CommandPlan.QUEUED, decision.plan)
        assertEquals(ServiceCommand.STOP, decision.state.queued)
        assertEquals(ServiceCommand.RESTART, decision.state.running)
    }

    @Test
    fun `a start behind a queued destroy is dropped`() {
        val state = planCommand(running(ServiceCommand.RESTART), ServiceCommand.DESTROY).state
        assertEquals(
            CommandPlan.DROPPED,
            planCommand(state, ServiceCommand.START).plan,
        )
    }

    @Test
    fun `a start behind a running destroy is dropped`() {
        val decision = planCommand(running(ServiceCommand.DESTROY), ServiceCommand.START)
        assertEquals(CommandPlan.DROPPED, decision.plan)
    }

    @Test
    fun `a destroy during a restart wins`() {
        val decision = planCommand(running(ServiceCommand.RESTART), ServiceCommand.DESTROY)
        assertEquals(CommandPlan.QUEUED, decision.plan)
        assertEquals(ServiceCommand.DESTROY, decision.state.queued)
        // The restart still runs - it is already past its decision point - and
        // the destroy tears down the child it produces. The service goes away
        // with nothing left running, which is what a destroy means.
        assertEquals(
            listOf(ServiceCommand.RESTART, ServiceCommand.DESTROY),
            executed(ServiceCommand.RESTART, ServiceCommand.DESTROY),
        )
    }

    @Test
    fun `a destroy replaces a stop queued behind a restart`() {
        val state = planCommand(running(ServiceCommand.RESTART), ServiceCommand.STOP).state
        val decision = planCommand(state, ServiceCommand.DESTROY)
        assertEquals(CommandPlan.QUEUED, decision.plan)
        assertEquals(ServiceCommand.DESTROY, decision.state.queued)
        assertEquals(ServiceCommand.RESTART, decision.state.running)
    }

    @Test
    fun `a stop behind a queued destroy is dropped`() {
        // The queued destroy already stops the child; a stop behind it would
        // only repeat that.
        val state = planCommand(running(ServiceCommand.RESTART), ServiceCommand.DESTROY).state
        assertEquals(CommandPlan.DROPPED, planCommand(state, ServiceCommand.STOP).plan)
        assertEquals(CommandPlan.DROPPED, planCommand(state, ServiceCommand.RESTART).plan)
        assertEquals(
            CommandPlan.DROPPED,
            planCommand(state, ServiceCommand.DESTROY).plan,
        )
    }

    @Test
    fun `a finished command hands over to what it queued`() {
        assertEquals(
            CommandState(ServiceCommand.STOP),
            commandFinished(running(ServiceCommand.RESTART).copy(queued = ServiceCommand.STOP)),
        )
    }

    @Test
    fun `a finished command with nothing queued leaves the path idle`() {
        assertEquals(CommandState(), commandFinished(running(ServiceCommand.STOP)))
    }

    @Test
    fun `nothing is ever queued behind an idle path`() {
        // A command queued behind nothing would strand: the handover happens
        // inside runCommand's loop, and no loop is running to pick it up. A
        // stranded stop is a gateway nothing can stop.
        val running = listOf<ServiceCommand?>(null) + ServiceCommand.entries
        for (current in running) {
            for (incoming in ServiceCommand.entries) {
                val decision = planCommand(CommandState(current), incoming)
                assert(decision.state.queued == null || decision.state.running != null) {
                    "$incoming queued a command behind an idle path: $decision"
                }
            }
        }
    }
}