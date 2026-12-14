package go.ninerouter.app

import android.os.Looper
import androidx.fragment.app.FragmentActivity
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The ordering the merge-into-active gesture runs behind.
 *
 * A merge copies one installation over the *active* one, so the destination is
 * the database a running gateway holds open: `db/data.sqlite`, the `-wal`
 * sidecar, `machine-id` and `auth/cli-secret` are rewritten in place over the
 * live files, and the result is a corrupt active install plus a rotated CLI
 * token every native call then 401s against. The switch and the database
 * export already gate their copies behind stop -> drain -> start; this is the
 * same gate on the third path.
 *
 * The stop call and the drain wait are device-only effects; their *order*
 * around the copy is not, and it is asserted here against the two observables
 * a JVM test has: the actions [GatewayService] was asked to perform, and the
 * files the migrator wrote. Deleting the STOP from the merge path is what this
 * suite fails on - the copy still lands, and nothing stopped the gateway.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MergeIntoActiveOrderTest {

    private lateinit var root: File
    private lateinit var store: DataDirStore

    /**
     * A port nothing answers on.
     *
     * The drain wait probes the configured port to learn whether the gateway
     * is still holding the database open. Pointing it at the real default
     * makes that question literal: a developer host (or a CI runner) with a
     * gateway already listening there answers the probe for the full drain
     * budget, and the merge refuses - a pass that depends on the host being
     * quiet is the flake AGENTS.md §7 forbids. A dead port gives every run
     * the same connection-refused answer.
     *
     * The same port is what [aRunningGateway] records the child against, so
     * no reach of this test can leave it.
     */
    private val deadPort = "21999"

    /** The child [aRunningGateway] started, destroyed in [tearDown]. */
    private var child: Process? = null

    @Before
    fun setUp() {
        root = File(
            RuntimeEnvironment.getApplication().cacheDir,
            "merge-order-${System.nanoTime()}",
        ).apply { mkdirs() }
        store = DataDirStore(RuntimeEnvironment.getApplication())
        GatewayConfig(RuntimeEnvironment.getApplication()).port = deadPort
    }

    @After
    fun tearDown() {
        // remove() only clears the claim; it does not stop anything, so a
        // recorded child outlives the run as an orphan without this.
        child?.destroy()
        InstanceRegistry.remove()
        root.deleteRecursively()
    }

    /** A folder that looks like a gateway installation that has been used. */
    private fun installation(dir: File): File {
        File(dir, "db").mkdirs()
        File(dir, "db/data.sqlite").writeText("database")
        File(dir, "auth").mkdirs()
        File(dir, "auth/cli-secret").writeText("secret")
        File(dir, "machine-id").writeText("machine")
        return dir
    }

    /**
     * A live child process, recorded the way [GatewayService] records one.
     *
     * The merge path reads `isRunning()` to decide whether to stop anything,
     * and that answer is "a process is alive". The port the drain would probe
     * has nothing on it, which is the drained case: the probe refuses at once
     * and settles without the poll loop.
     *
     * The recorded address is [deadPort], not the gateway's real default:
     * [GatewayService.stopGateway] reads it back out of [InstanceRegistry]
     * before it reads the configuration, so a child recorded against 20130
     * makes every stop POST /api/version/shutdown at whatever a developer
     * happens to be running there. The assertion below pins it.
     */
    private fun aRunningGateway() {
        val started = ProcessBuilder("sleep", "30").start()
        child = started
        InstanceRegistry.put(started, "127.0.0.1", deadPort.toInt())
    }

    /** The actions [GatewayService] was asked to perform, in order. */
    private fun startedActions(): List<String> =
        shadowOf(RuntimeEnvironment.getApplication()).getAllStartedServices().mapNotNull { it.action }

    /**
     * Runs the main looper until [done] holds, or gives up after five seconds.
     *
     * The merge finishes on a worker thread and resumes on the main looper, so
     * a single `idle()` can return before the resume is even posted. The bound
     * is a ceiling, not a wait: the condition polled is the observable outcome
     * itself, so a pass needs no time to elapse and a fail reads as a failed
     * assertion rather than a hang.
     */
    private fun idleUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!done()) Thread.sleep(5)
        }
    }

    private fun withSettings(body: (SettingsFragment) -> Unit) {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = SettingsFragment()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
        body(fragment)
        controller.pause().stop().destroy()
    }

    /**
     * The bug, end to end: with the gateway running - the normal case, since
     * Settings is reachable while it runs - the merge used to copy into the
     * active directory with no stop and no drain wait, rewriting the live
     * database in place. The gateway is now stopped before the copy and
     * started again after it, the same ordering the switch and the database
     * export use.
     */
    @Test
    fun `a running gateway is stopped before the merge copies and started again after`() {
        val active = installation(File(root, "active"))
        File(active, "db/keep.sqlite").writeText("the active install's own database")
        val source = installation(File(root, "source"))
        val activeEntry = store.add("active", active.absolutePath, isContentUri = false)
        // activate = false: the second add must not take the active mark.
        val sourceEntry = store.add(
            "source",
            source.absolutePath,
            isContentUri = false,
            activate = false,
        )
        aRunningGateway()

            // The address the stop will use. GatewayService reads it out of the
            // registry before it reads the configuration, so a child recorded
            // against the gateway's real default would have the merge POST
            // /api/version/shutdown at whatever a developer is running there.
            assertEquals(
                "the child is recorded against the dead port, not the live gateway default",
                deadPort.toInt(),
                InstanceRegistry.address()!!.second,
            )

        withSettings { fragment ->
            val before = startedActions()
            fragment.mergeIntoActiveForTest(sourceEntry)
            // The entry's removal is the merge's terminal observable: it runs
            // in the Moved branch, after the copy. The START is asserted
            // against the same moment, after the entry is already gone.
            idleUntil {
                store.entries().none { it.id == sourceEntry.id } &&
                    GatewayService.ACTION_START in startedActions().drop(before.size)
            }

            assertEquals(
                listOf(GatewayService.ACTION_STOP, GatewayService.ACTION_START),
                startedActions().drop(before.size),
            )
            // The copy the gate was protecting did happen, whole.
            assertEquals("database", File(active, "db/data.sqlite").readText())
            assertEquals("machine", File(active, "machine-id").readText())
            assertEquals("secret", File(active, "auth/cli-secret").readText())
            // The active installation's own rows were not a rollback target.
            assertTrue(
                "the merge destroyed the destination's own database",
                File(active, "db/keep.sqlite").isFile,
            )
            // The entry is gone, and the active mark did not move.
            assertTrue(
                "the merged entry outlived its merge",
                store.entries().none { it.id == sourceEntry.id },
            )
            assertTrue(
                "the merge moved the active mark",
                store.entries().single { it.id == activeEntry.id }.active,
            )
        }
    }

    /**
     * The other half of the invariant: a gateway that is already down is not
     * stopped again and is not started afterwards. A merge that started the
     * gateway as a side effect of being run from a screen left open after a
     * stop is a start the operator never asked for.
     */
    @Test
    fun `a stopped gateway merges with neither a stop nor a start`() {
        val active = installation(File(root, "active"))
        val source = installation(File(root, "source"))
        store.add("active", active.absolutePath, isContentUri = false)
        val sourceEntry = store.add(
            "source",
            source.absolutePath,
            isContentUri = false,
            activate = false,
        )

        withSettings { fragment ->
            val before = startedActions()
            fragment.mergeIntoActiveForTest(sourceEntry)
            idleUntil { store.entries().none { it.id == sourceEntry.id } }

            assertEquals(emptyList<String>(), startedActions().drop(before.size))
            assertEquals("database", File(active, "db/data.sqlite").readText())
            assertTrue(
                "the merged entry outlived its merge",
                store.entries().none { it.id == sourceEntry.id },
            )
        }
    }
}