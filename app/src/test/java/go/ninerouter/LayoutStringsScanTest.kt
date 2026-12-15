package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every label a layout draws is a string resource, not a literal.
 *
 * A literal `android:text` renders the English in every locale the app
 * carries, and it cannot be translated, so it is a static English-only label
 * in a 635-string corpus where everything else is externalized. The two the
 * terminal card shipped - `gateway.log` and `UTF-8 · LF` - are now resources,
 * and this scan keeps the next literal from being the one that ships.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LayoutStringsScanTest {

    @Test
    fun `no layout hardcodes its text`() {
        val module = moduleDir()
        val layoutDir = File(module, "src/main/res/layout")
        val offenders = layoutDir.listFiles { file -> file.extension == "xml" }
            ?.sortedBy { it.name }
            ?.flatMap { file ->
                Regex("""android:text="([^"]*)"""").findAll(file.readText())
                    .filter { it.groupValues[1].startsWith("@string/").not() }
                    .map { "${file.name}: android:text=\"${it.groupValues[1]}\"" }
            }
            .orEmpty()

        assertTrue(
            "every android:text must be a @string/ reference; hardcoded: $offenders",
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