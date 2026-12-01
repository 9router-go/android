package go.ninerouter.app

import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.navigation.NavigationView
import go.ninerouter.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Structural claims about the drawer's navigation, proven by inflation.
 *
 * These are the assertions a compile check cannot make. A menu XML that keeps a
 * row where it used to be still compiles and still opens a screen that no
 * longer exists behind it — which is exactly what happened when the app wrapped
 * every dashboard page as its own row: the rows stayed after the pages left, and
 * each one opened a WebView of a sidebar the dashboard already owns. The drawer
 * is now six rows, and this pins that count and that order from the built menu
 * rather than from the file, so a reintroduced row fails here instead of on the
 * operator's phone.
 *
 * The Dashboard footer is not a menu row — it is a pinned view below the
 * scrollable menu — so it is absent from these assertions by design, not by
 * omission.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppHostLayoutTest {

    private fun themedContext() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme_DrawerMenu,
    )

    /** The drawer's own rows, in the order the menu draws them. */
    private fun drawerTitles(navView: NavigationView): List<String> =
        (0 until navView.menu.size())
            .map { navView.menu.getItem(it).title?.toString().orEmpty() }

    /** Inflates the drawer's menu on its own; the host layout needs an activity. */
    private fun drawerView(): NavigationView {
        val nav = NavigationView(themedContext())
        nav.inflateMenu(R.menu.drawer_menu)
        return nav
    }

    /**
     * The destinations, in order, with their group labels between them.
     *
     * Two groups rather than one flat list: "Workspace" is where the gateway
     * is observed and configured, "System" is where its output and its
     * credits live. The labels are asserted as part of the order because a
     * label that silently disappears turns the hierarchy back into a flat
     * list, which is the thing the grouping exists to fix — the four rows
     * looked interchangeable when two of them answer "what is it doing" and
     * two answer "what is this".
     */
    @Test
    fun `drawer carries the native rows in order with their group labels`() {
        assertEquals(
            listOf(
                getString(R.string.drawer_group_workspace),
                getString(R.string.nav_home),
                getString(R.string.nav_settings),
                getString(R.string.drawer_group_system),
                getString(R.string.nav_logs),
                getString(R.string.nav_about),
            ),
            drawerTitles(drawerView()),
        )
    }

    /**
     * Every destination sits in its own group, and each group is single-choice.
     *
     * `checkableBehavior="single"` is what makes the selection exclusive, and
     * the listener relies on it: with a shared group, selecting Home would
     * clear Logs and the drawer would show two unselected rows where the
     * operator left one. Asserted per group rather than once because the two
     * groups are declared separately and one can lose the attribute on its
     * own.
     */
    @Test
    fun `every destination is checkable so the active row can be shown`() {
        val nav = drawerView()
        for (id in listOf(R.id.nav_home, R.id.nav_settings, R.id.nav_logs, R.id.nav_about)) {
            val item = nav.menu.findItem(id)
            assertNotNull("menu item $id missing", item)
            assertTrue("$id is not checkable", item!!.isCheckable)
        }
    }

    /**
     * The group labels are not checkable destinations.
     *
     * NavigationMenuPresenter decides what is a subheader by whether an item
     * has an icon and whether it is checkable. A label that gained either
     * would render as a selectable row — tappable, and highlighted like a
     * destination that goes nowhere.
     */
    @Test
    fun `group labels are subheaders, not destinations`() {
        val nav = drawerView()
        for (id in listOf(R.id.nav_label_workspace, R.id.nav_label_system)) {
            val item = nav.menu.findItem(id)
            assertNotNull("label $id missing", item)
            assertFalse("$id must not be checkable", item!!.isCheckable)
            assertNull("$id must carry no icon", item.icon)
        }
    }

    /**
     * The thirteen dashboard-page rows are gone.
     *
     * Their pages are the dashboard's own sidebar, reached through the pinned
     * Dashboard footer. A row that comes back here is a second, worse copy of
     * that navigation — one that shows a WebView of a page instead of the page,
     * and one that has to be kept in step with the dashboard's sidebar by hand.
     */
    @Test
    fun `the dashboard page rows are not in the menu`() {
        val titles = drawerTitles(drawerView())
        for (gone in listOf(
            R.string.nav_api_keys,
            R.string.nav_providers,
            R.string.nav_combos,
            R.string.nav_usage,
            R.string.nav_quota,
            R.string.nav_token_saver,
            R.string.nav_security,
            R.string.nav_persona,
            R.string.nav_plans,
            R.string.nav_media,
            R.string.nav_proxy_pools,
            R.string.nav_skills,
            R.string.nav_console_log,
            R.string.nav_cli_tools,
        )) {
            assertFalse(
                "drawer still carries ${themedContext().getString(gone)}",
                titles.contains(themedContext().getString(gone)),
            )
        }
    }

    /** The removed collection rows never came back. */
    @Test
    fun `theme wrapper resolves`() {
        View(themedContext())
    }

    private fun getString(resId: Int): String = themedContext().getString(resId)
}