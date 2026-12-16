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
 * The night label's face is the one defect the heading scan leaves out:
 * LabelMedium sets `regular` + `bold` at night and the real `medium` face by
 * day, so the same 12sp eyebrow reads two weights. The label test below pins
 * that style's face and its lack of a synthetic bold.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NightThemeParityTest {

    @Test
    fun `no night text appearance adds a synthetic bold`() {
        val module = moduleDir()
        val night = File(module, "src/main/res/values-night/themes.xml").readText()
        val offenders = HEADINGS.mapNotNull { name ->
            val body = styleBody(night, name)
            if (body.contains("android:textStyle")) {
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

    @Test
    fun `night and light agree on the label face`() {
        val module = moduleDir()
        val night = File(module, "src/main/res/values-night/themes.xml").readText()
        val light = File(module, "src/main/res/values/themes.xml").readText()

        val nightFace = fontFace(styleBody(night, LABEL))
        val lightFace = fontFace(styleBody(light, LABEL))
        assertTrue(
            "$LABEL must wear light's face ($lightFace) at night; night declares $nightFace",
            nightFace != null && nightFace == lightFace,
        )
        assertTrue(
            "$LABEL must not layer a synthetic bold on that face at night; light sets no android:textStyle",
            !styleBody(night, LABEL).contains("android:textStyle"),
        )
    }

    /** One style's inner XML, or empty when the style is absent. */
    private fun styleBody(xml: String, name: String): String =
        Regex("""<style name="$name"[^>]*>(.*?)</style>""", RegexOption.DOT_MATCHES_ALL)
            .find(xml)
            ?.groupValues
            ?.get(1)
            .orEmpty()

    /** The font resource a style body points at, or null when it names none. */
    private fun fontFace(body: String): String? =
        Regex("""android:fontFamily">([^<]+)<""").find(body)?.groupValues?.get(1)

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

/** The label text appearance whose face must agree across the two themes. */
private val LABEL = "TextAppearance.App.LabelMedium"