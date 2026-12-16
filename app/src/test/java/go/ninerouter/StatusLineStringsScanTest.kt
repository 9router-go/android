package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * No status line is painted from a Kotlin literal.
 *
 * [LayoutStringsScanTest] covers the layouts: every `android:text` there must
 * be a `@string/` reference. A label built in code has no layout to scan, so
 * the installer's two outcome lines - "Installer opened. Confirm it to
 * finish." and "Install failed: …" - shipped as Kotlin literals beside a
 * 900-resource corpus: English-only under every locale the app carries, and
 * invisible to the layout scan. Both are resources now, and this scan keeps
 * the next code-built literal from being the one that ships.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StatusLineStringsScanTest {

    @Test
    fun `no status line is painted from a literal`() {
        val offenders = mutableListOf<String>()
        moduleDir().walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.path.contains("/src/main/") }
            .sortedBy { it.path }
            .forEach { file ->
                PAINTED_LITERAL.findAll(code(file)).forEach { match ->
                    val literal = match.groupValues[1]
                    if (literal.isNotBlank()) {
                        offenders += "${file.name}: ${match.value.trim().take(80)}"
                    }
                }
            }
        assertTrue(
            "a status line must come from a string resource; literals: " +
                offenders.joinToString(" | "),
            offenders.isEmpty(),
        )
    }

    /** The file's code, comment lines blanked so prose cannot redden the scan. */
    private fun code(file: File): String =
        file.readText().lines()
            .joinToString("\n") { if (it.trimStart().startsWith("//")) "" else it }

    /** The module directory, found by walking up to the settings source. */
    private fun moduleDir(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/java/go/ninerouter/SettingsFragment.kt").isFile) {
            dir = dir.parentFile
        }
        return dir
            ?: error("cannot find the module source tree from ${File("").absolutePath}")
    }

    private companion object {
        /**
         * A string literal painted into a UI text target: assigned to a
         * `.text`, returned from a `fold` outcome lambda, or passed to a Toast.
         */
        val PAINTED_LITERAL = Regex(
            """(?:\.text\s*=\s*|(?:onSuccess|onFailure)\s*=\s*\{\s*|Toast\.makeText\([^)]*)"([^"\n]*)""",
        )
    }
}