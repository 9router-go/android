package go.ninerouter.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The grant dies with the row.
 *
 * `releaseUriGrant` drops the persisted SAF permission when a removed entry
 * goes away; without it a folder the operator removed from the list keeps its
 * read/write permission to the app for as long as the app is installed — the
 * leak the method's own KDoc names. Nothing tested the release: deleting the
 * call failed no suite.
 *
 * The proof is the resolver's own ledger: the remove answer carries the entry's
 * id, and the persisted grant for its tree uri is gone afterwards. A second
 * grant the removal never touched survives.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsUriGrantReleaseTest {

    private lateinit var controller: ActivityController<FragmentActivity>

    @Before
    fun launchSettings() {
        controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = SettingsFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
    }

    @After
    fun closeSettings() {
        controller.close()
    }

    @Test
    fun `removing a content-uri location releases its persisted grant`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val uri = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3ADocuments",
        )
        val entry = DataDirStore(app).add("Picked folder", uri.toString(), isContentUri = true)
        app.contentResolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        assertTrue(
            "the grant should be held before the removal",
            app.contentResolver.persistedUriPermissions.any { it.uri == uri },
        )

        removeAnswer(entry.id)

        assertEquals(
            "the removed location's grant outlived the row",
            0,
            app.contentResolver.persistedUriPermissions.count { it.uri == uri },
        )
    }

    @Test
    fun `removing one location leaves the others' grants alone`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val store = DataDirStore(app)
        val keep = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3AKeep",
        )
        val drop = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3ADrop",
        )
        store.add("Keep", keep.toString(), isContentUri = true)
        val dropEntry = store.add("Drop", drop.toString(), isContentUri = true)
        app.contentResolver.takePersistableUriPermission(keep, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        app.contentResolver.takePersistableUriPermission(drop, Intent.FLAG_GRANT_READ_URI_PERMISSION)

        removeAnswer(dropEntry.id)

        assertEquals(
            "the survivor's grant should still be held",
            1,
            app.contentResolver.persistedUriPermissions.count { it.uri == keep },
        )
        assertEquals(0, app.contentResolver.persistedUriPermissions.count { it.uri == drop })
    }

    /** The remove-location dialog's answer, as the row's own gesture publishes it. */
    private fun removeAnswer(entryId: String) {
        controller.get().supportFragmentManager.setFragmentResult(
            RemoveLocationDialog.REQUEST_KEY,
            bundleOf(
                RemoveLocationDialog.KEY_ACTION to RemoveLocationDialog.ACTION_REMOVE,
                RemoveLocationDialog.KEY_ENTRY_ID to entryId,
            ),
        )
    }
}