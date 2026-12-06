package go.ninerouter.app

import go.ninerouter.app.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The three workerUrl defects in [ReachabilitySection], pinned where they
 * lived.
 *
 * All three are silent: a settings write on a value nobody typed, a branch
 * no radio can reach, and a hint for a field no mode shows. None of them
 * throws, and none of them shows up on a screen that looks right, so each is
 * asserted here as the rule rather than as a symptom.
 *
 * The assertions are deliberately split between the class's own surface
 * (reflection over the client and the backup identity, so a re-added method
 * fails here rather than at review) and the source tree (a call-shape grep,
 * the same shape `DeadApiSurfaceTest` uses), because the defects are exactly
 * "this code exists and nothing can reach it".
 */
class ReachabilityWorkerUrlWritesTest {
    /**
     * The start path must not write the mapping service.
     *
     * It PUT `/api/settings` with a `tunnelWorkerUrl` read out of the last
     * status poll, into a field no mode shows, so the only value it could
     * ever send back was the gateway's own - and a dashboard edit made
     * between the poll and the enable was silently clobbered. The enable
     * request has never carried the key: the gateway reads it from its
     * stored settings row, so this write was the app's second, weaker, copy
     * of a setting the dashboard owns.
     */
    @Test
    fun `the start path writes no tunnelWorkerUrl setting`() {
        assertFalse(
            "TunnelApiClient must not expose a settings write the section cannot justify",
            TunnelApiClient::class.java.declaredMethods.map { it.name }.contains("setWorkerUrl"),
        )
        val calls = moduleSources().filter { Regex("""\.\s*setWorkerUrl\s*\(""").containsMatchIn(it.second) }
        assertTrue(
            "files still calling setWorkerUrl: " + calls.map { it.first.path },
            calls.isEmpty(),
        )
        // The section's only legitimate settings write is the import's gate,
        // which goes through DashboardSettingsStore; a raw route literal here
        // is a second, unreviewed writer.
        val section = moduleSources().single { it.first.name == "ReachabilitySection.kt" }.second
        assertFalse(
            "ReachabilitySection must not PUT /api/settings itself",
            section.contains("\"/api/settings\""),
        )
    }

    /**
     * The backup restore must not read as if it handled the mapping service.
     *
     * `modeFields` never shows `field_worker_url_layout` in any mode (pinned
     * in `ReachabilityModeFieldsTest`), so the branch keyed on it could
     * never fire, and the export deliberately blanks the same key - the
     * import writing it back would restore a host the operator never chose
     * in this app.
     */
    @Test
    fun `no backup fill is keyed on the worker url field`() {
        assertFalse(
            "TunnelBackup.Identity must not claim a workerUrl the document never carries",
            TunnelBackup.Identity::class.java.declaredMethods.map { it.name }.contains("getWorkerUrl"),
        )
        val section = moduleSources().single { it.first.name == "ReachabilitySection.kt" }.second
        assertFalse(
            "fillFromBackup must not branch on a field no mode shows",
            section.contains("R.id.field_worker_url_layout in shown"),
        )
        val identityReads = moduleSources()
            .filter { it.first.name != "ReachabilityWorkerUrlWritesTest.kt" }
            .filter { it.second.contains("identity.workerUrl") }
        assertTrue(
            "files still reading identity.workerUrl: " + identityReads.map { it.first.path },
            identityReads.isEmpty(),
        )
    }

    /**
     * The worker hint is gated on the field it explains.
     *
     * It was made visible in quick mode while the field it explains is gone
     * in every mode, so the operator read instructions for a box that was
     * not on screen. The rule is the field's own visibility, asserted here
     * for every mode including the unselected group, so a future mode that
     * shows the field turns the hint back on with it.
     */
    @Test
    fun `the worker hint follows the worker url field's visibility`() {
        assertFalse(
            "quick shows the stable ID, not the mapping service",
            ReachabilitySection.workerUrlFieldShown(R.id.tunnel_mode_quick),
        )
        assertFalse(
            ReachabilitySection.workerUrlFieldShown(R.id.tunnel_mode_named),
        )
        assertFalse(
            ReachabilitySection.workerUrlFieldShown(R.id.tunnel_mode_auto),
        )
        // -1 is RadioGroup's "nothing checked", the state between inflation
        // and attach(); it resolves to quick, which does not show the field.
        assertFalse(
            ReachabilitySection.workerUrlFieldShown(-1),
        )
    }

    /** Every Kotlin source in this module, with its path for failure messages. */
    private fun moduleSources(): List<Pair<File, String>> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/java/go/ninerouter").isDirectory) {
            dir = dir.parentFile
        }
        val module = dir ?: error("cannot find the module source tree from " + File("").absolutePath)
        return module.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it to it.readText() }
            .toList()
    }
}