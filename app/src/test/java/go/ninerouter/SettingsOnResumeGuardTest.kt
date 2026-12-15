package go.ninerouter.app

import org.junit.Test

/**
 * A resume that reaches the fragment before its view did.
 *
 * Every lateinit field `SettingsFragment.onResume` reads is guarded by an
 * `::field.isInitialized` check except `reachability.refresh()` — the
 * landmine shape AGENTS.md §6 records, where the guard exists on every
 * sibling but the one field whose assignment sits at the end of
 * `onCreateView`. The call graph assigns before onResume today, so this is
 * defence in depth: a raw fragment whose `onCreateView` never ran is exactly
 * the shape that dereferenced the unassigned `lateinit`.
 *
 * The call is the assertion: the six guarded reads fall through their checks,
 * and `reachability.refresh()` throws `UninitializedPropertyAccessException`
 * on the defect — which fails this test by its own name.
 */
class SettingsOnResumeGuardTest {

    @Test
    fun `a resume before the view exists leaves reachability untouched`() {
        // No view, no host: onCreateView never ran, so no field is
        // initialized and every guard read is false.
        SettingsFragment().onResume()
    }
}