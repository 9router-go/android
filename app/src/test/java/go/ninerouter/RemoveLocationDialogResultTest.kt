package go.ninerouter.app

import android.view.View
import androidx.fragment.app.FragmentActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The remove-location dialog's three answers as fragment results, which is the
 * only shape that survives a rotation.
 *
 * The dialog's callbacks were instance fields, and the framework saves none of
 * a fragment's fields: the dialog restored by a rotation answered with a null
 * callback and the row never went. The entry id now rides in the result so the
 * host can find the entry even after its own re-creation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoveLocationDialogResultTest {

    @Test
    fun `each row answers with its action and the entry it was opened with`() {
        val controller: ActivityController<FragmentActivity> =
            Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fm = controller.get().supportFragmentManager
        val seen = mutableListOf<Pair<String, String>>()
        fm.setFragmentResultListener(RemoveLocationDialog.REQUEST_KEY, controller.get()) { _, args ->
            seen.add(
                args.getString(RemoveLocationDialog.KEY_ACTION)!! to
                    args.getString(RemoveLocationDialog.KEY_ENTRY_ID)!!,
            )
        }
        val entry = DataDirEntry(
            id = "row-42",
            label = "Old folder",
            path = "/storage/old",
            isContentUri = false,
            active = false,
        )

        fun showAndTap(rowId: Int) {
            RemoveLocationDialog.newInstance(
                entry = entry,
                canMerge = true,
                nextActiveLabel = "Current folder",
            ).show(fm, "remove_location")
            fm.executePendingTransactions()
            fm.findFragmentByTag("remove_location")!!
                .requireView()
                .findViewById<View>(rowId)
                .performClick()
            fm.executePendingTransactions()
        }

        showAndTap(R.id.remove_option_keep)
        showAndTap(R.id.remove_option_merge)
        showAndTap(R.id.remove_option_export)

        assertEquals(
            listOf(
                RemoveLocationDialog.ACTION_REMOVE to "row-42",
                RemoveLocationDialog.ACTION_MERGE to "row-42",
                RemoveLocationDialog.ACTION_EXPORT to "row-42",
            ),
            seen,
        )
        controller.close()
    }
}