package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Night declares no synthetic bold on a heading light leaves at the semibold face.
 *
 * All three heading appearances set `plus_jakarta_sans_semibold` (weight 600) in
 * both themes. `android:textStyle="bold"` layered on top of a real 600 face is a
 * synthetic bold: it thickens every heading on every screen the moment the operator
 * switches to dark, while light keeps them at the face's own weight. Light sets no
 * `textStyle` on these styles, so night must not either.
 *
 * The night label's `regular` + `bold` is a different defect on a different style
 * and is tracked separately; this scan covers the headings only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NightThemeParityTest {

    @Test
    fun `no night text appearance adds a synthetic bold`() {
        val module = moduleDir()
        val night = File(module, "src/main/res/values-night/themes.xml").readText()
        val offenders = HEADINGS.mapNotNull { name ->
            val body = Regex("""<style name="$name"[^>]*>(.*?)</style>""", RegexOption.DOT_MATCHES_ALL)
                .find(night)
                ?.groupValues
                ?.get(1)
            if (body != null && body.contains("android:textStyle")) {
                "$name declares android:textStyle at night"
            } else {
                null
            }
        }

        assertTrue(
            "night must not thicken a heading light leaves at the semibold face; unremoved: $offenders",
            offenders.isEmpty(),
        )
    }

    /** The module directory, found by walking up to a res tree. */
    private fun moduleDir(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/res/values").isDirectory) {
            dir = dir.parentFile
        }
        return dir
            ?: error("cannot find the module res tree from ${File("").absolutePath}")
    }
}

/** The heading text appearances whose light side sets the semibold face and no bold. */
private val HEADINGS = listOf(
    "TextAppearance.App.HeadlineSmall",
    "TextAppearance.App.TitleMedium",
    "TextAppearance.App.TitleSmall",
)