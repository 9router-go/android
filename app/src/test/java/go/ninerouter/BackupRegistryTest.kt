package go.ninerouter.app

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * What [BackupRegistry] remembers about the archives the app wrote.
 *
 * `suggestedName` was the only archive bookkeeping there was: it names a file
 * about to be written, and nothing records one that was. The registry keeps a
 * row per successful export — name, uri, timestamp, byte count — so an operator
 * thinning a long history can list and prune from inside the app, and the
 * keep-newest rule stops the history growing without bound.
 *
 * The write is gated on the export's success branch: a failed export — the
 * gateway still running, storage unavailable — must leave no row describing an
 * archive that was never written.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupRegistryTest {

    private fun registry(): BackupRegistry =
        BackupRegistry(RuntimeEnvironment.getApplication())

    @Before
    fun clearTheRegistry() {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("backup_registry", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `three exports under a keep-two rule prune the oldest`() {
        val registry = registry()
        registry.record(
            DataDirBackup.Result.Exported(files = 3, bytes = 100L),
            name = "one.zip", uri = "content://archive/one", at = 1_000L, keep = 2,
        )
        registry.record(
            DataDirBackup.Result.Exported(files = 3, bytes = 200L),
            name = "two.zip", uri = "content://archive/two", at = 2_000L, keep = 2,
        )
        registry.record(
            DataDirBackup.Result.Exported(files = 3, bytes = 300L),
            name = "three.zip", uri = "content://archive/three", at = 3_000L, keep = 2,
        )

        val entries = registry.entries()
        assertEquals("a keep-two rule must leave exactly two rows", 2, entries.size)
        assertEquals("the oldest export must be the one pruned", "three.zip", entries[0].name)
        assertEquals("the second-newest must be kept", "two.zip", entries[1].name)
        assertTrue(
            "the pruned row must be gone, not merely older",
            entries.none { it.name == "one.zip" },
        )
        assertEquals(
            "the recorded byte count must be the export's own",
            300L,
            entries[0].bytes,
        )
    }

    @Test
    fun `a failed export records nothing`() {
        val registry = registry()
        registry.record(
            DataDirBackup.Result.Failed(reason = "storage unavailable"),
            name = "never.zip", uri = "content://archive/never", at = 1_000L,
        )
        assertTrue(
            "a failed export must leave no row behind",
            registry.entries().isEmpty(),
        )
    }

    @Test
    fun `a successful export records name uri bytes and time`() {
        val registry = registry()
        registry.record(
            DataDirBackup.Result.Exported(files = 2, bytes = 4_096L),
            name = "9router-backup.zip", uri = "content://archive/9router-backup.zip", at = 7_000L,
        )
        val entry = registry.entries().single()
        assertEquals("9router-backup.zip", entry.name)
        assertEquals("content://archive/9router-backup.zip", entry.uri)
        assertEquals(4_096L, entry.bytes)
        assertEquals(7_000L, entry.at)
    }
}