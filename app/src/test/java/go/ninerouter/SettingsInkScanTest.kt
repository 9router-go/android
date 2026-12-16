package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Settings inks from the app's own tokens.
 *
 * The Settings screen paints one text role through two attribute families:
 * its layout resolves `?android:attr/textColorPrimary/Secondary` while
 * HomeFragment paints the same role with `MaterialColors.getColor`
 * over the app tokens (colorOnSurface / colorOnSurfaceVariant). Only the
 * app tokens are defined by values/ and values-night/, so a screen that
 * reads the platform attribute outside those definitions drifts from Home's
 * ink. This scan keeps the Settings layout on the app tokens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsInkScanTest {

    @Test
    fun `settings inks from the app tokens`() {
        val layout = File(moduleDir(), "src/main/res/layout/fragment_settings.xml")
        val offenders = Regex("""\?android:attr/textColor[A-Za-z]*""")
            .findAll(layout.readText())
            .map { it.value }
            .toList()

        assertTrue(
            "fragment_settings.xml must resolve text colors through the app " +
                "tokens (?attr/colorOnSurface, ?attr/colorOnSurfaceVariant), " +
                "found platform references: $offenders",
            offenders.isEmpty(),
        )
    }

    /** The module directory, found by walking up to a layout dir. */
    private fun moduleDir(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/res/layout").isDirectory) {
            dir = dir.parentFile
        }
        return dir
            ?: error("cannot find the module res tree from ${File("").absolutePath}")
    }
}