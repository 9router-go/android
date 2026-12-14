package go.ninerouter.app

import java.io.File
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The update status line's size suffix, pinned against the locale leak it
 * carried.
 *
 * Every other number this app draws goes through `String.format(Locale.US, …)`
 * — the telemetry rows, the usage cards — because a phone whose locale writes
 * `42,5` for `42.5` (de, fr, id, most of the world) rendered the
 * locale-sensitive figures with a comma while every other card on the same
 * screen used a dot. The two update-size sites called the no-locale overload
 * of `String.format`, which reads `Locale.getDefault()`: a German or French
 * operator read `v1.9.18 (67,2 MB)` where the rest of the screen spelled
 * `67.2`.
 *
 * The tests run under a comma-decimal locale on purpose: the fixed code must
 * still spell the dot, which is the whole claim.
 */
class UpdateSizeLocaleTest {

    /** The default this class found, restored on teardown. */
    private var previousDefault: Locale = Locale.getDefault()

    @Before
    fun commaLocale() {
        // Every test class in this module shares one JVM, so the default in
        // force when this class runs is a side effect of which classes ran
        // before it - not US. Capture it, or teardown would hand the next
        // class a locale this one chose.
        previousDefault = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(previousDefault)
    }

    /**
     * The teardown restores the default this class found, not a hardcoded US.
     *
     * Every test class in the module shares one JVM, so "restore US" is right
     * only when the JVM started in US: a run with `-Duser.language=id`, or
     * any class that ran before this one and left its own default, would have
     * that default silently overwritten here. The captured value is the only
     * correct one to put back.
     */
    @Test
    fun `the locale teardown restores the captured default`() {
        // A default this class did not choose, standing in for whatever the
        // shared JVM carries when this class runs.
        Locale.setDefault(Locale.JAPAN)
        val before = Locale.getDefault()

        commaLocale()
        assertEquals(Locale.GERMANY, Locale.getDefault())

        restoreLocale()
        assertEquals(before, Locale.getDefault())
    }

    @Test
    fun `the update size suffix keeps the dot in a comma-decimal locale`() {
        assertEquals(" (67.2 MB)", updateSizeSuffix(67_179_034))
    }

    @Test
    fun `a release with no size gets no suffix`() {
        assertNull(updateSizeSuffix(0))
    }

    @Test
    fun `the no-locale format the call sites used spelled the comma`() {
        // The defect itself, reproduced under the locale this suite runs in:
        // the one-argument `String.format` extension resolves its format
        // against `Locale.getDefault()`, and a German default spells the
        // decimal separator as a comma. The fixed helper must not.
        assertEquals(" (67,2 MB)", " (%.1f MB)".format(67_179_034 / 1_000_000.0))
    }

    @Test
    fun `no locale-less decimal format call remains in main sources`() {
        // Source-shaped so it also covers a call site this suite does not
        // know about: any `"…%.Nf…".format(…)` or `String.format("…%.Nf…", …)`
        // whose arguments name no Locale still renders on the device's locale.
        val offenders = mutableListOf<String>()
        moduleDir().walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.path.contains("/src/main/") }
            .forEach { file ->
                DECIMAL_CALLS.findAll(file.readText()).forEach { match ->
                    val call = match.value
                    if (call.contains(DECIMAL_CONVERSION) && !call.contains("Locale")) {
                        offenders += "${file.name}: ${call.take(80)}"
                    }
                }
            }
        assertTrue(
            "locale-less decimal format calls in app/src/main: " +
                offenders.joinToString(" | "),
            offenders.isEmpty(),
        )
    }

    /** The module directory, found by walking up to the settings source. */
    private fun moduleDir(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/java/go/ninerouter/SettingsFragment.kt").isFile) {
            dir = dir.parentFile
        }
        return dir
            ?: error("cannot find the module source tree from " + File("").absolutePath)
    }

    private companion object {
        /** A float conversion with an explicit fraction: comma vs dot. */
        val DECIMAL_CONVERSION = Regex("""%[-+ 0,(#]*[0-9]*\.[0-9]+[fe]""")

        /** Every format call: the one-argument extension and String.format. */
        val DECIMAL_CALLS =
            Regex(""""[^"\n]*"\.format\(|String\.format\([^)\n]*""")
    }
}