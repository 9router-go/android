package go.ninerouter.app

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * What a control surface hears when the gateway changes state.
 *
 * Nothing used to announce a transition: a quick-settings tile or a widget
 * could only poll [InstanceRegistry] from its own lifecycle, and a tile and
 * the service could disagree for a whole poll interval. [GatewayService] now
 * announces its transition points — the start's registration, the stop's
 * release, the waiter's exit branch — through [GatewayStateBroadcast].
 *
 * What this pins, per the issue's test plan: drive a stop and the listener
 * hears STOPPED for the command; drive a child that exits on its own and the
 * listener hears STOPPED for the exit; and the passes that are not a
 * transition — a replaced child's exit, a start that never registered —
 * announce nothing. A stop releases the claim before the shutdown, so the
 * child's later exit is not a second "stopped": the gateway was already
 * announced stopped by the command that took it down.
 *
 * The start path is driven the way [GatewayStartThreadTest] drives it — a
 * staged binary through the service's real command path — so the announcements
 * pinned here are the production ones, not a test double's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayStateBroadcastTest {

    private lateinit var app: Context
    private lateinit var controller: ServiceController<GatewayService>
    private val heard = CopyOnWriteArrayList<GatewayStateBroadcast.GatewayState>()
    private lateinit var listener: GatewayStateBroadcast.Listener

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        // Pin the gateway address at a port this class binds and closes: the
        // stop path's teardown and shutdown request must reach nothing, and
        // the default port 20130 is exactly what a dev box has a live
        // 9router-go listening on (GatewayProbeTest pins the same way).
        val dead = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        deadPort = dead.localPort
        dead.close()
        GatewayConfig(app).apply {
            host = "127.0.0.1"
            port = deadPort.toString()
        }
        heard.clear()
        listener = GatewayStateBroadcast.Listener { state -> heard.add(state) }
        GatewayStateBroadcast.addListener(listener)
        controller = Robolectric.buildService(GatewayService::class.java).create()
    }

    @After
    fun tearDown() {
        GatewayStateBroadcast.removeListener(listener)
        InstanceRegistry.remove()
        controller.destroy()
        GatewayConfig(app).apply {
            host = GatewayConfig.DEFAULT_HOST
            port = GatewayConfig.DEFAULT_PORT.toString()
        }
    }

    private var deadPort = 0

    /** A live stand-in child that exits on its own, recorded as the start path records one. */
    private fun recordAChild(aliveSeconds: String = "0.1"): Process =
        ProcessBuilder("sleep", aliveSeconds).start().also {
            InstanceRegistry.put(it, "127.0.0.1", deadPort)
        }

    private fun send(action: String) {
        controller.get().onStartCommand(
            Intent(app, GatewayService::class.java).setAction(action),
            0,
            1,
        )
    }

    /** Polls, bounded, for [predicate]; the command path runs off the main thread. */
    private fun pollUntil(timeoutMs: Long = 10_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(20)
        }
        return predicate()
    }

    /**
     * The issue's first case: drive a stop. The command releases the claim and
     * announces STOPPED exactly once; the child's exit afterwards is not a
     * second announcement — the stop already told the world.
     */
    @Test
    fun `a stop announces stopped once for the command`() {
        val child = recordAChild()
        send(GatewayService.ACTION_STOP)
        assertTrue(
            "the stop command must announce STOPPED, heard: $heard",
            pollUntil { heard.contains(GatewayStateBroadcast.GatewayState.STOPPED) },
        )
        // Settle: the drain ends with the child's exit and the waiter's
        // replaced-branch, neither of which is a transition to announce.
        Thread.sleep(1_000)
        child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(
            "a stop must announce STOPPED exactly once, heard: $heard",
            listOf(GatewayStateBroadcast.GatewayState.STOPPED),
            heard.toList(),
        )
    }

    /**
     * The issue's second case: a child that exits on its own. The start
     * registers (RUNNING) and the waiter's exit branch announces STOPPED —
     * the transition a polling surface used to discover a poll interval late.
     */
    @Test
    fun `the child's own exit announces stopped`() {
        // A staged binary that exits at once: the real start path execs it,
        // registers it, and its waiter wakes on the exit.
        val staged = File(GatewayBinary.stagedDir(app), "lib9router.so").apply {
            parentFile?.mkdirs()
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true, true)
        }
        try {
            send(GatewayService.ACTION_START)
            assertTrue(
                "the start must announce RUNNING and the exit STOPPED, heard: $heard",
                pollUntil(15_000) {
                    heard.contains(GatewayStateBroadcast.GatewayState.RUNNING) &&
                        heard.contains(GatewayStateBroadcast.GatewayState.STOPPED)
                },
            )
            assertEquals(
                "the sequence must be RUNNING then STOPPED, heard: $heard",
                listOf(
                    GatewayStateBroadcast.GatewayState.RUNNING,
                    GatewayStateBroadcast.GatewayState.STOPPED,
                ),
                heard.toList(),
            )
        } finally {
            staged.delete()
        }
    }

    /** A restart announces RESTARTING: the child is being replaced, not stopped. */
    @Test
    fun `a restart announces restarting first`() {
        recordAChild("5")
        send(GatewayService.ACTION_RESTART)
        assertTrue(
            "the restart must announce RESTARTING, heard: $heard",
            pollUntil { heard.contains(GatewayStateBroadcast.GatewayState.RESTARTING) },
        )
        assertEquals(
            "RESTARTING must be the first thing heard: $heard",
            GatewayStateBroadcast.GatewayState.RESTARTING,
            heard.first(),
        )
    }

    /** A start that never registered announces nothing: fail() has no transition to announce. */
    @Test
    fun `a failed start announces nothing`() {
        val empty = File(app.cacheDir, "empty-nativeLibraryDir").apply { mkdirs() }
        val original = app.applicationInfo.nativeLibraryDir
        app.applicationInfo.nativeLibraryDir = empty.absolutePath
        try {
            heard.clear()
            send(GatewayService.ACTION_START)
            // The command path is asynchronous: give the failure room to land,
            // then assert silence.
            Thread.sleep(2_000)
            assertTrue("a failed start must announce nothing, heard: $heard", heard.isEmpty())
        } finally {
            app.applicationInfo.nativeLibraryDir = original
        }
    }
}