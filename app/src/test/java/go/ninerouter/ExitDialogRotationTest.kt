package go.ninerouter.app

import android.view.View
import androidx.fragment.app.FragmentActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The exit dialog's "Stop and leave" against a rotation, which is where the
 * choice stopped being answered.
 *
 * The dialog is a DialogFragment, so a rotation restores it - but the host
 * wired the action as an instance field (`onLeave`), and the framework saves
 * none of a fragment's fields. After the back-press -> rotate sequence the
 * restored dialog's callback was null, so "Stop and leave" dismissed and did
 * nothing at all. The same click passes without the rotation, which is why it
 * survived.
 *
 * The action now travels as a fragment result, so the choice reaches the
 * listener the host registers in every `onCreate` regardless of how often the
 * activity is re-created. The dialog's own tag is the one the host shows it
 * under ("dialog_exit").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExitDialogRotationTest {

    @Test
    fun `Stop and leave still leaves after a rotation`() {
        val controller: ActivityController<AppHostActivity> =
            Robolectric.buildActivity(AppHostActivity::class.java).setup()
        val opened = controller.get()
        // Home is up: a back press there asks the exit question.
        opened.onBackPressed()
        opened.supportFragmentManager.executePendingTransactions()
        assertNotNull(
            "the back press did not ask the exit question",
            opened.supportFragmentManager.findFragmentByTag("dialog_exit"),
        )

        controller.recreate()

        val recreated = controller.get()
        val dialog = recreated.supportFragmentManager.findFragmentByTag("dialog_exit")
        assertNotNull("the exit dialog did not survive the rotation", dialog)
        dialog!!.requireView().findViewById<View>(R.id.exit_confirm).performClick()

        assertTrue(
            "\"Stop and leave\" was a no-op after the rotation",
            recreated.isFinishing,
        )
        controller.close()
    }
}