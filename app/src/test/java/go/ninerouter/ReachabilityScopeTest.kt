package go.ninerouter.app

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.isActive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * Which scope the settings screen's reachability section runs on.
 *
 * AGENTS.md §4.4 is the contract: anything that touches a view or
 * `requireContext()` launches on `viewLifecycleOwner.lifecycleScope`, because
 * `lifecycleScope` outlives the view. The section paints into its card from
 * network callbacks — `refresh`, `loadPasswordState`, `maybeStartQuick`, the
 * enable/stop paths — so a scope that survives the view is a tab switch during a
 * request reaching a destroyed view: the "Fragment ... not attached to a
 * context" landmine, where the fragment is still on the back stack and the app
 * closes. The sibling sections on this screen already run on the view's scope;
 * this pins the reachability one to the same rule.
 *
 * The section is launched from the fragment rather than inflated standalone,
 * because the claim is about the fragment's wiring, not about the section in
 * isolation: a section that owns the right scope when the host hands it the
 * wrong one is not the fix.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReachabilityScopeTest {

    /**
     * Launches the settings screen the way a navigation tap does: the fragment
     * added to a live activity, `onCreateView` having run.
     */
    private fun launchSettings(): Pair<ActivityController<FragmentActivity>, SettingsFragment> {
        val controller: ActivityController<FragmentActivity> =
            Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = SettingsFragment()
        controller.get().supportFragmentManager
            .beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
        return controller to fragment
    }

    @Test
    fun `the reachability section runs on the view lifecycle scope`() {
        val (controller, fragment) = launchSettings()
        val scope = fragment.reachability.scopeForTest
        // Same instance, not merely an equivalent scope: `lifecycleScope` is
        // memoised per Lifecycle, so identity is the question being asked.
        assertTrue(
            "the section must run on the view's scope, not the fragment's",
            scope === fragment.viewLifecycleOwner.lifecycleScope,
        )
        assertTrue(
            "the fragment's scope outlives the view - a section on it paints a dead card",
            scope !== fragment.lifecycleScope,
        )
        controller.pause().stop().destroy()
    }

    /**
     * The tab-switch regression: a refresh in flight when the view goes away
     * must not be able to finish painting.
     *
     * Detaching the fragment is the shape of the bug — `onDestroyView` has run
     * and the fragment itself is still alive on the back stack, which is
     * exactly the state where the fragment's own scope would still be running
     * the refresh. The section's scope is cancelled here, so the status read
     * that comes back after the switch has nowhere left to paint.
     */
    @Test
    fun `a destroyed view cancels an in-flight refresh`() {
        val (controller, fragment) = launchSettings()
        val scope = fragment.reachability.scopeForTest
        // The reads suspend on IO under Robolectric's paused looper, so they
        // are genuinely in flight when the transaction below runs: the point is
        // whose job gets cancelled, not whether a gateway answered.
        fragment.reachability.refresh()
        assertTrue("the refresh should be in flight", scope.isActive)
        controller.get().supportFragmentManager
            .beginTransaction()
            .detach(fragment)
            .commitNowAllowingStateLoss()
        assertFalse(
            "a section still running after its view was destroyed paints a dead card",
            scope.isActive,
        )
        // The fragment itself survives the detach - only its view is gone, which
        // is why the fragment's scope is the wrong one to hand a section.
        assertTrue(
            "the fragment should still be alive on the back stack",
            fragment.lifecycleScope.isActive,
        )
        controller.pause().stop().destroy()
    }
}