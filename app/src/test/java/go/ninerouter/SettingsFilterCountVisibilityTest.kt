package go.ninerouter.app

import android.content.Context
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The search counter speaks only when it has something to say.
 *
 * `updateFilterCount` writes the "N of M rows shown" line only while a query
 * is in the box AND the query hides something. The strings themselves are
 * pinned by the pluralise-the-counters work; this rule was not: nothing failed
 * if the counter showed for a blank query, or for a query that matched every
 * row — a "2 of 2 rows shown" line claiming a filter is narrowing a list that
 * is not narrowed at all, right where the operator is deciding which folder
 * keeps the gateway's database.
 *
 * The proof is the counter's own visibility through the search box: blank
 * query gone, query matching all gone, query hiding rows visible with both
 * numbers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsFilterCountVisibilityTest {

    private lateinit var controller: ActivityController<FragmentActivity>

    @Before
    fun launchSettings() {
        // Three saved locations, so the search box is on screen: the list mode
        // only shows it once the rows pass the scroll threshold.
        val store = DataDirStore(ApplicationProvider.getApplicationContext<Context>())
        store.add("Alpha", "/storage/emulated/0/Alpha", isContentUri = false)
        store.add("Bravo", "/storage/emulated/0/Bravo", isContentUri = false)
        store.add("Charlie", "/storage/emulated/0/Charlie", isContentUri = false)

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
    fun `a blank query keeps the counter hidden`() {
        assertEquals(View.GONE, countView().visibility)
    }

    @Test
    fun `a query that hides nothing keeps the counter hidden`() {
        // "a" is inside every label and every path on this roster.
        filterBox().setText("a")
        assertEquals(View.GONE, countView().visibility)
    }

    @Test
    fun `a query that hides rows shows both numbers`() {
        filterBox().setText("lph")
        val count = countView()
        assertEquals(View.VISIBLE, count.visibility)
        assertEquals("2 of 4 rows shown", count.text.toString())
    }

    private fun filterBox(): EditText =
        controller.get().findViewById(R.id.data_dir_filter)

    private fun countView(): TextView =
        controller.get().findViewById(R.id.data_dir_filter_count)
}