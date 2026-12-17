package go.ninerouter.app

import android.net.Uri
import android.os.Looper
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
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
 * Which directory the Settings screen hands [DataDirBackup].
 *
 * The gateway resolves its database at `DATA_DIR/db/data.sqlite`, while
 * [DataDirStore.effectiveDir] answers with the data directory itself - the
 * folder that also holds `jwt-secret`, `machine-id`, `auth/cli-secret` and
 * `uploads`. Export and restore used to be pointed at the data directory,
 * where `data.sqlite` does not exist: the export always failed with "no
 * database to back up yet", and a *valid* restore swapped the whole data
 * directory aside and deleted it, credentials and uploads included, then
 * reported "restored" over a database the gateway never reads (the restored
 * file lands beside `db/`, not inside it).
 *
 * The effects run through the fragment the way the operator triggers them,
 * with the picker's stream registered against a shadow content resolver -
 * see MergeIntoActiveOrderTest.withSettings and DatabaseMaintenanceTest for
 * the same pattern. A gateway that is not running gets plain IO under
 * [databaseIoSteps], so neither test needs a port.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataDirBackupTargetTest {

    /** The 16 bytes a real SQLite database opens with. */
    private val SQLITE_MAGIC = "SQLite format 3\u0000"

    private lateinit var root: File
    private lateinit var store: DataDirStore

    @Before
    fun setUp() {
        root = File(
            RuntimeEnvironment.getApplication().cacheDir,
            "backup-target-${System.nanoTime()}",
        ).apply { mkdirs() }
        store = DataDirStore(RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() {
        InstanceRegistry.remove()
        root.deleteRecursively()
    }

    /**
     * A data directory laid out the way the gateway lays one out: the
     * database under `db/`, the credentials and uploads beside it.
     */
    private fun dataDir(dir: File): File {
        dir.mkdirs()
        File(dir, "db").mkdirs()
        File(dir, "db/data.sqlite-wal").writeBytes(wal())
        File(dir, "jwt-secret").writeText("old-secret")
        File(dir, "machine-id").writeText("machine")
        File(dir, "uploads").mkdirs()
        File(dir, "uploads/photo.bin").writeText("photo")
        return dir
    }

    /**
     * A write-ahead log the way SQLite writes one beside a 512-byte-page
     * database: the export in [archiveOf] carries it, and a restore of that
     * archive has to accept it - a garbage WAL is what
     * [DataDirRestoreValidationTest]'s plausibility read refuses. The salts
     * and checksums stay zero; the plausibility read does not checksum.
     */
    private fun wal(): ByteArray {
        val wal = ByteArray(32 + 24 + 512)
        byteArrayOf(0x37, 0x7f, 0x06, 0x82.toByte()).copyInto(wal)
        wal[5] = 0x2d // file format 3007000, big-endian
        wal[6] = 0xe2.toByte()
        wal[7] = 0x18
        wal[10] = 0x02 // page size 512, big-endian
        return wal
    }

    /**
     * A self-consistent database file - the magic, a 512-byte page, a change
     * counter that matches version-valid-for and a one-page in-header size.
     * A fixture without that header is one the fixed code refuses, which is
     * what [DataDirRestoreValidationTest] pins; this one has to pass it.
     */
    private fun db(payload: String, pages: Int = 1): String {
        val head = ByteArray(512 * pages)
        SQLITE_MAGIC.toByteArray(Charsets.ISO_8859_1).copyInto(head)
        head[16] = 0x02 // page size 512, big-endian
        head[17] = 0x00
        head[27] = 0x01 // change counter
        head[28] = (pages shr 24).toByte()
        head[29] = (pages shr 16).toByte()
        head[30] = (pages shr 8).toByte()
        head[31] = pages.toByte() // in-header database size in pages
        head[95] = 0x01 // version-valid-for, so that size is authoritative
        payload.toByteArray(Charsets.UTF_8).copyInto(head, 100)
        return String(head, Charsets.ISO_8859_1)
    }

    private fun statusOf(fragment: SettingsFragment): TextView =
        fragment.requireView().findViewById(R.id.data_dir_status)

    /** See MergeIntoActiveOrderTest.withSettings. */
    private fun withSettings(body: (SettingsFragment) -> Unit) {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = SettingsFragment()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
        body(fragment)
        controller.pause().stop().destroy()
    }

    /** Runs the main looper until [done] holds; see DatabaseMaintenanceTest.idleUntil. */
    private fun idleUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!done()) Thread.sleep(5)
        }
    }

    private fun exporting(): String =
        RuntimeEnvironment.getApplication().getString(R.string.data_dir_exporting)

    private fun restoring(): String =
        RuntimeEnvironment.getApplication().getString(R.string.data_dir_restoring)

    /** An archive of a second installation's database, taken the correct way. */
    private fun archiveOf(payload: String): ByteArrayOutputStream {
        val source = dataDir(File(root, "source"))
        File(source, "db/data.sqlite").writeText(db(payload))
        val archive = ByteArrayOutputStream()
        val result = DataDirBackup.export(File(source, "db"), archive)
        assertTrue("expected an export, got $result", result is DataDirBackup.Result.Exported)
        return archive
    }

    /**
     * The bug, end to end: an export of the active folder wrote an empty
     * archive, because it looked for `DATA_DIR/data.sqlite` while the
     * gateway writes `DATA_DIR/db/data.sqlite`.
     */
    @Test
    fun `an export carries the database the gateway writes`() {
        val live = dataDir(File(root, "live"))
        File(live, "db/data.sqlite").writeText(db("live-database"))
        store.add("live", live.absolutePath, isContentUri = false)

        val archive = ByteArrayOutputStream()
        val uri = Uri.parse("content://go.ninerouter.app/backup.zip")
        shadowOf(RuntimeEnvironment.getApplication().contentResolver)
            .registerOutputStream(uri, archive)

        withSettings { fragment ->
            fragment.exportDatabaseForTest(uri)
            idleUntil { statusOf(fragment).text.toString() != exporting() }
        }

        val names = mutableListOf<String>()
        var content: String? = null
        ZipInputStream(ByteArrayInputStream(archive.toByteArray())).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                names += entry.name
                if (entry.name == "data.sqlite") content = zip.readBytes().toString(Charsets.ISO_8859_1)
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        assertTrue("the archive carried $names", names.contains("data.sqlite"))
        assertEquals(db("live-database"), content)
    }

    /**
     * The destructive half: a restore used to swap the whole data directory
     * aside and delete it, so `jwt-secret`, `machine-id` and `uploads` went
     * with it and the database itself was left unread (it landed beside
     * `db/`, where the gateway never looks). The live database must be
     * replaced where it actually lives, and everything else must survive.
     */
    @Test
    fun `a restore replaces the database in place and leaves the rest of the folder alone`() {
        val archive = archiveOf("restored-database")
        val live = dataDir(File(root, "live"))
        File(live, "db/data.sqlite").writeText(db("live-database"))
        store.add("live", live.absolutePath, isContentUri = false)

        val uri = Uri.parse("content://go.ninerouter.app/restore.zip")
        shadowOf(RuntimeEnvironment.getApplication().contentResolver)
            .registerInputStream(uri, ByteArrayInputStream(archive.toByteArray()))

        withSettings { fragment ->
            fragment.restoreDatabaseForTest(uri)
            idleUntil { statusOf(fragment).text.toString() != restoring() }
        }

        assertEquals(
            db("restored-database"),
            File(live, "db/data.sqlite").readText(),
        )
        assertEquals("old-secret", File(live, "jwt-secret").readText())
        assertEquals("machine", File(live, "machine-id").readText())
        assertTrue("uploads/photo.bin was destroyed", File(live, "uploads/photo.bin").isFile)
    }

    /**
     * The stale row: a cancelled picker left its pending removal behind, and
     * the plain "Backup" button's export then answered the field it should
     * never have seen and removed a row whose archive the operator
     * cancelled. The pending entry is keyed to its own launch now, and the
     * cancel drops it, so the row survives the next plain export.
     */
    @Test
    fun `a cancelled export picker removes no row`() {
        val live = dataDir(File(root, "live"))
        File(live, "db/data.sqlite").writeText(db("live-database"))
        val entry = store.add("live", live.absolutePath, isContentUri = false)

        val archive = ByteArrayOutputStream()
        val uri = Uri.parse("content://go.ninerouter.app/backup.zip")
        shadowOf(RuntimeEnvironment.getApplication().contentResolver)
            .registerOutputStream(uri, archive)

        withSettings { fragment ->
            // The row's gesture, cancelled: the picker is launched for this
            // entry and the operator answers with a cancel.
            fragment.exportThenRemoveForTest(entry)
            fragment.onExportPicked(null)
            // The plain "Backup" button, the same launcher: its success must
            // find no pending removal waiting on it.
            fragment.exportDatabaseForTest(uri)
            idleUntil { statusOf(fragment).text.toString() != exporting() }
        }

        assertTrue(
            "the cancelled row was removed anyway: ${store.entries().map { it.id }}",
            store.entries().any { it.id == entry.id },
        )
    }

    /**
     * The other door into the same launcher: the plain "Backup" button
     * re-keys the pending entry at launch, so a row an earlier gesture left
     * behind cannot be answered by this export's success either.
     */
    @Test
    fun `the plain backup launch orphans no earlier pending removal`() {
        val live = dataDir(File(root, "live"))
        File(live, "db/data.sqlite").writeText(db("live-database"))
        val entry = store.add("live", live.absolutePath, isContentUri = false)

        val archive = ByteArrayOutputStream()
        val uri = Uri.parse("content://go.ninerouter.app/backup.zip")
        shadowOf(RuntimeEnvironment.getApplication().contentResolver)
            .registerOutputStream(uri, archive)

        withSettings { fragment ->
            // The row's gesture, still unanswered when the operator turns
            // to the plain button instead.
            fragment.exportThenRemoveForTest(entry)
            fragment.requireView().findViewById<android.widget.Button>(R.id.button_backup_db)
                .performClick()
            fragment.exportDatabaseForTest(uri)
            idleUntil { statusOf(fragment).text.toString() != exporting() }
        }

        assertTrue(
            "an earlier gesture's row was removed anyway: ${store.entries().map { it.id }}",
            store.entries().any { it.id == entry.id },
        )
    }
}