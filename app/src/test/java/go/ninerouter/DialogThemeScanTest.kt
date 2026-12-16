package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every confirmation dialog in the app is built from the Material
 * builder, the family the app's own dialogs already use.
 *
 * Four dialogs still went through the platform AlertDialog.Builder -
 * the Logs screen's clear confirmation, Settings' APK-update and
 * binary-update offers, and the dashboard settings discard - so one
 * confirmation family reads as another product's. This scan is what
 * keeps the next one from shipping.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DialogThemeScanTest {

    @Test
    fun `no confirmation dialog is built from the platform builder`() {
        val module = moduleDir()
        val offenders = File(module, "src/main")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                Regex("""AlertDialog\.Builder\(""")
                    .findAll(file.readText())
                    .map { "${file.relativeTo(module).path}: AlertDialog.Builder(" }
            }
            .toList()

        assertTrue(
            "every dialog must use MaterialAlertDialogBuilder; platform builders: $offenders",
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