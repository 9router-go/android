package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * No layout pairs an explicit android:fontFamily with
 * android:textStyle="bold": synthetic bold thickens a real face's strokes
 * and counters alike, reading as a heavier, wider label than the semibold
 * faces values/themes.xml documents as the intended weight.
 *
 * view_app_bar's app-name TextView is the first hit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyntheticBoldScanTest {

    @Test
    fun `no layout pairs a fontFamily with textStyle=bold`() {
        val layoutDir = File(moduleDir(), "src/main/res/layout")
        val offenders = mutableListOf<String>()
        layoutDir.listFiles { file -> file.extension == "xml" }!!
            .sortedBy { it.name }
            .forEach { file ->
                val text = Regex("(?s)<!--.*?-->").replace(file.readText(), "")
                Regex("""<[A-Za-z][^>]*>""").findAll(text).forEach { match ->
                    val tag = match.value
                    val hasFace = tag.contains("android:fontFamily=")
                    val hasBold = Regex("""android:textStyle="bold"""").containsMatchIn(tag)
                    if (hasFace && hasBold) {
                        offenders += file.name
                    }
                }
            }

        assertTrue(
            "fontFamily paired with textStyle=\"bold\": ${offenders.distinct().sorted()}",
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
