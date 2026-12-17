package go.ninerouter.app

import android.content.Context

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pins the two behaviours that decide whether an operator can use one location.
 *
 * Both were missing rather than broken: there was no way to de-select a saved
 * folder, and picking a folder twice made two rows for one database. The tests
 * exist because both are easy to reintroduce - a `setActive`-only API feels
 * complete until an operator asks how to go back to the app's own storage.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataDirStoreTest {

    private fun store() = DataDirStore(RuntimeEnvironment.getApplication())

    @Test
    fun `clearing active leaves no entry active`() {
        val store = store()
        store.add(label = "first", path = "/tmp/one", isContentUri = false)
        store.add(label = "second", path = "/tmp/two", isContentUri = false)

        store.clearActive()

        assertTrue(
            "expected no entry to hold the active mark",
            store.entries().none { it.active },
        )
    }

    @Test
    fun `clearing active keeps the entries so they can be switched back to`() {
        val store = store()
        store.add(label = "keep", path = "/tmp/keep", isContentUri = false)

        store.clearActive()

        // The rows must survive: "use the default for now" is not "forget where
        // my data is", and re-picking a folder the app already holds a grant for
        // would be a round trip through the system picker.
        assertEquals(1, store.entries().size)
    }

    @Test
    fun `the default resolves again once active is cleared`() {
        val store = store()
        val added = store.add(label = "picked", path = "/tmp/picked", isContentUri = false)
        assertTrue("a fresh entry is the active one", added.active)

        store.clearActive()

        assertEquals(null, store.active())
    }

    @Test
    fun `adding the same path twice does not make two rows`() {
        val store = store()
        store.add(label = "Documents", path = "/tmp/documents", isContentUri = false)

        val again = store.add(label = "Documents", path = "/tmp/documents", isContentUri = false)

        assertEquals(1, store.entries().size)
        // The existing entry comes back rather than a new one, so the row the
        // operator already sees stays the only row.
        assertEquals(store.entries().first().id, again.id)
    }

    @Test
    fun `adding the same path twice leaves it active`() {
        val store = store()
        store.add(label = "picked", path = "/tmp/picked", isContentUri = false)
        store.clearActive()

        val again = store.add(label = "picked", path = "/tmp/picked", isContentUri = false)

        // A re-pick is an operator saying "use this one", which has to win even
        // when the entry already existed and had been de-selected.
        assertTrue(again.active)
        assertTrue(store.entries().single { it.id == again.id }.active)
    }

    @Test
    fun `different paths stay distinct`() {
        val store = store()
        store.add(label = "one", path = "/tmp/one", isContentUri = false)
        store.add(label = "two", path = "/tmp/two", isContentUri = false)

        assertEquals(2, store.entries().size)
    }

    @Test
    fun `removing the active entry leaves another active rather than none`() {
        val store = store()
        val first = store.add(label = "first", path = "/tmp/one", isContentUri = false)
        val second = store.add(label = "second", path = "/tmp/two", isContentUri = false)

        store.remove(second.id)

        // Falling back to no active would silently return the gateway to the
        // app-private folder, which is not the folder the operator chose.
        assertFalse(store.entries().any { it.id == second.id })
        assertTrue("the remaining entry takes over", store.entries().single().active)
        assertEquals(first.id, store.active()?.id)
    }

    @Test
    fun `removing the last entry leaves nothing active`() {
        val store = store()
        val only = store.add(label = "only", path = "/tmp/only", isContentUri = false)

        store.remove(only.id)

        assertTrue(store.entries().isEmpty())
        assertEquals(null, store.active())
    }

    @Test
    fun `an entry added without activation leaves the active one alone`() {
        val store = store()
        val active = store.add(label = "running", path = "/tmp/running", isContentUri = false)

        val restored = store.add(
            label = "restored",
            path = "/tmp/restored",
            isContentUri = false,
            activate = false,
        )

        // The whole point of the flag: putting a row back must not re-point the
        // gateway. Exactly one active is kept, and it is the one that was
        // already active before the row arrived.
        assertFalse("a restored row must not be active", restored.active)
        assertEquals(active.id, store.active()?.id)
        assertEquals("still exactly one active", 1, store.entries().count { it.active })
    }

    @Test
    fun `adding without activation still writes the row`() {
        val store = store()
        store.add(label = "running", path = "/tmp/running", isContentUri = false)

        val restored = store.add(
            label = "restored",
            path = "/tmp/restored",
            isContentUri = false,
            activate = false,
        )

        // A row the operator cannot see is not restored. The flag changes who is
        // active, never whether the entry exists.
        assertTrue(store.entries().any { it.id == restored.id })
        assertEquals(2, store.entries().size)
    }

    @Test
    fun `re-picking a listed folder without activation keeps the active mark`() {
        val store = store()
        val active = store.add(label = "running", path = "/tmp/running", isContentUri = false)
        val other = store.add(label = "other", path = "/tmp/other", isContentUri = false)
        assertEquals(other.id, store.active()?.id)

        val rePicked = store.add(
            label = "running",
            path = "/tmp/running",
            isContentUri = false,
            activate = false,
        )

        // An already-listed path is re-read, not duplicated - and with the flag
        // off it must not take the active mark off the row that holds it now.
        assertEquals(2, store.entries().size)
        assertFalse("the re-picked row must not become active", rePicked.active)
        assertEquals(other.id, store.active()?.id)
        assertTrue("the originally active row keeps its mark", store.entries().first { it.id == other.id }.active)
    }

    @Test
    fun `selecting an entry stamps when it was used`() {
        val store = store()
        val added = store.add(label = "picked", path = "/tmp/picked", isContentUri = false)

        store.setActive(added.id, now = 1_000L)

        assertEquals(1_000L, store.active()?.lastUsedAt)
    }

    @Test
    fun `re-picking a listed folder moves its lastUsedAt`() {
        val store = store()
        val added = store.add(label = "Documents", path = "/tmp/documents", isContentUri = false)
        // The first use of the row, held at a synthetic time: the real clock
        // is already far past it, so the re-pick below has room to move the
        // stamp without a sleep in the test.
        store.setActive(added.id, now = 1_000L)

        // The path is listed and already active, so the earlier "activate if
        // it was not" path does nothing - a re-pick by an operator who tapped
        // a folder that is already in use is still "use this one", and the
        // rows are ordered most-recently-used, so a folder just re-chosen
        // cannot keep the stamp of its first selection.
        val beforeRepick = System.currentTimeMillis()
        store.add(label = "Documents", path = "/tmp/documents", isContentUri = false)

        val stamp = store.entries().single().lastUsedAt
        assertTrue("expected the stamp to move off the first use", stamp > 1_000L)
        assertTrue("expected the stamp to be the re-pick, not an older moment", stamp >= beforeRepick)
    }

    @Test
    fun `selecting a different entry leaves the previous stamp where it was`() {
        val store = store()
        val first = store.add(label = "first", path = "/tmp/first", isContentUri = false)
        store.setActive(first.id, now = 1_000L)
        val second = store.add(label = "second", path = "/tmp/second", isContentUri = false)

        store.setActive(second.id, now = 9_000L)

        // The stamp belongs to the gesture, not to the row: a folder the operator
        // left keeps the time they left it, which is what makes the ordering
        // below the active row say anything.
        val entries = store.entries()
        assertEquals(1_000L, entries.first { it.id == first.id }.lastUsedAt)
        assertEquals(9_000L, entries.first { it.id == second.id }.lastUsedAt)
    }

    @Test
    fun `restoring a row does not stamp it as used`() {
        val store = store()
        val active = store.add(label = "running", path = "/tmp/running", isContentUri = false)
        store.setActive(active.id, now = 5_000L)

        val restored = store.add(
            label = "back",
            path = "/tmp/back",
            isContentUri = false,
            activate = false,
        )

        // 0, not "now": the entry has never been the active one, and claiming it
        // was would put a never-used row above folders the operator really did
        // switch between.
        assertEquals(0L, restored.lastUsedAt)
        assertEquals(5_000L, store.active()?.lastUsedAt)
    }

    @Test
    fun `an entry saved without the stamp reads back as unused`() {
        // Write the shape an older build wrote - no "lastUsedAt" key at all -
        // into the same SharedPreferences file the store opens, then read it back
        // through the store. `optLong` reports 0, so the row survives instead of
        // being dropped for a missing field.
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("data_dir_store", Context.MODE_PRIVATE)
            .edit()
            .putString(
                "entries",
                """[{"id":"old-1","label":"Documents","path":"/tmp/old","contentUri":false,"active":false}]""",
            )
            .commit()

        val entries = DataDirStore(context).entries()

        assertEquals(1, entries.size)
        assertEquals("Documents", entries.single().label)
        assertEquals(0L, entries.single().lastUsedAt)
    }

    @Test
    fun `a duplicate label is suffixed so the rows can be told apart`() {
        val store = store()
        store.add(label = "Documents", path = "/tmp/documents-a", isContentUri = false)

        val second = store.add(label = "Documents", path = "/tmp/documents-b", isContentUri = false)

        // [DataDirEntry.displayLabel] reads the stored label first, so two rows
        // labelled "Documents" are indistinguishable in a long list even though
        // they point at different directories.
        assertEquals("Documents #2", second.label)
    }

    @Test
    fun `a third duplicate takes the next free suffix`() {
        val store = store()
        store.add(label = "Documents", path = "/tmp/a", isContentUri = false)
        store.add(label = "Documents", path = "/tmp/b", isContentUri = false)

        val third = store.add(label = "Documents", path = "/tmp/c", isContentUri = false)

        assertEquals("Documents #3", third.label)
    }

    @Test
    fun `a freed label is reused rather than holding a permanent gap`() {
        val store = store()
        val first = store.add(label = "Documents", path = "/tmp/a", isContentUri = false)
        store.add(label = "Documents", path = "/tmp/b", isContentUri = false)
        store.remove(first.id)

        // The numbering is a label, not identity: what a click resolves through is
        // the entry's stored id. Holding the freed name back would leave permanent
        // gaps in a list nobody asked to memorise.
        val third = store.add(label = "Documents", path = "/tmp/c", isContentUri = false)

        assertEquals("Documents", third.label)
        // And the rows are still distinct, which is the property that matters.
        assertEquals(2, store.entries().size)
        assertTrue("expected two different labels", store.entries().map { it.label }.toSet().size == 2)
    }

    @Test
    fun `distinct labels are left alone`() {
        val store = store()
        val only = store.add(label = "Downloads", path = "/tmp/downloads", isContentUri = false)

        assertEquals("Downloads", only.label)
    }

    @Test
    fun `a suffix does not hide a duplicate path`() {
        val store = store()
        store.add(label = "Documents", path = "/tmp/same", isContentUri = false)

        // Same path, same label: still one entry. The suffix is for distinct
        // folders that share a name, not a second row for one directory.
        val again = store.add(label = "Documents", path = "/tmp/same", isContentUri = false)

        assertEquals(1, store.entries().size)
        assertEquals("Documents", again.label)
    }

    /**
     * An id the store does not hold deactivates nothing.
     *
     * The switch's callback captures an entry before an async confirm and
     * passes its id afterwards, so the row can be gone - removed, or the list
     * rewritten by a restore - by the time setActive runs. The old map wrote
     * `active = false` to every entry and back only to the match, so a miss
     * left the store with nothing active: effectiveDir fell back to
     * filesDir/data, the next start read a different DATA_DIR, and every
     * screen answered 401 against a machine-id the app regenerated.
     */
    @Test
    fun `two spellings of one directory through a symlink stay one row`() {
        // /sdcard/9router and /storage/emulated/0/9router are one directory on
        // a device - /sdcard is a symlink to /storage/emulated/0 - so the store
        // must not keep a row per spelling: both resolveDir answers name one
        // database, and a migration warning between them names a move that
        // cannot happen. A temp tree with a symlinked alias stands in for the
        // device's /sdcard -> /storage/emulated/0 link.
        val root = java.nio.file.Files.createTempDirectory("datadir").toFile()
        val real = File(root, "storage/emulated/0/9router").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(
            File(root, "sdcard").toPath(),
            java.nio.file.Paths.get("storage", "emulated", "0"),
        )

        val store = store()
        store.add(label = "via sdcard", path = File(root, "sdcard/9router").path, isContentUri = false)

        val again = store.add(label = "via storage", path = real.path, isContentUri = false)

        assertEquals(1, store.entries().size)
        assertEquals(store.entries().single().id, again.id)
        // The row is stored against the directory it resolves to, so a later
        // dedupe sees the same spelling the gateway runs against.
        assertEquals(real.canonicalPath, store.entries().single().path)
    }

    @Test
    fun `a write over a corrupt entries blob is refused so the blob survives`() {
        // A read that cannot parse the blob at all answers empty, so the next
        // write would persist that empty interpretation over the operator's
        // only copy of their list - one malformed character erasing every
        // saved data directory. The write is refused instead, and the bytes
        // stay exactly where they were.
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("data_dir_store", Context.MODE_PRIVATE)
        prefs.edit().putString("entries", "{not json").commit()

        DataDirStore(context).add(label = "after", path = "/tmp/after", isContentUri = false)

        assertEquals("{not json", prefs.getString("entries", null))
    }

    @Test
    fun `setActive with an unknown id leaves the active entry active`() {
        val store = store()
        val active = store.add(label = "running", path = "/tmp/running", isContentUri = false)

        store.setActive("gone")

        assertEquals(active.id, store.active()?.id)
        assertEquals("still exactly one active", 1, store.entries().count { it.active })
    }

    /**
     * An entry the store cannot resolve is not "nothing chosen yet".
     *
     * The fallback to the app-private folder is the right answer only when no
     * entry holds the active mark. A path sitting under a regular file cannot
     * be created (`mkdirs` fails), and answering the default there re-points
     * the gateway, its token and every screen at a folder the list does not
     * show as active - silently. The entry's own folder is the answer instead,
     * so the callers' existing failure paths report the unreachability.
     */
    @Test
    fun `an unresolvable active entry reports its own folder rather than the default`() {
        val context = RuntimeEnvironment.getApplication()
        // A regular file where the entry's parent directory would be: mkdirs
        // cannot create a directory under a file, so the entry never resolves.
        val blocker = File(context.cacheDir, "an098-blocker").apply { writeText("not a directory") }
        val unreachable = File(blocker, "data")
        val store = DataDirStore(context)
        store.add(label = "sd", path = unreachable.absolutePath, isContentUri = false)
        assertTrue("fixture: the new entry is the active one", store.entries().single().active)

        val resolved = store.effectiveDir(context)

        assertEquals("the unreachable folder is reported, not the default", unreachable, resolved)
        assertFalse(
            "the default must not be silently substituted",
            resolved == DataDirStore.fallbackDir(context.filesDir),
        )
    }
}