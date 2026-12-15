package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every switch on every layout is named for a screen reader.
 *
 * A switch whose meaning lives only in the sibling TextView announces
 * "switch, off" with no field name when TalkBack focus lands on it, because
 * nothing links the control to the label. The advanced-settings switch was
 * that switch: no `android:text`, no `contentDescription`, and no
 * `labelFor` on the label above it. Every other switch in the app either
 * carries its own text or has a label pointing at it, and this scan is what
 * keeps the next unlabelled one from shipping.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SwitchLabelForScanTest {

    @Test
    fun `every material switch is named by text contentDescription or labelFor`() {
        val module = moduleDir()
        val layoutDir = File(module, "src/main/res/layout")
        val offenders = layoutDir.listFiles { file -> file.extension == "xml" }
            ?.sortedBy { it.name }
            ?.flatMap { file ->
                val text = file.readText()
                val labels = Regex("""android:labelFor="@\+?id/([A-Za-z_][A-Za-z0-9_]*)"""")
                    .findAll(text)
                    .map { it.groupValues[1] }
                    .toSet()
                Regex("""<com\.google\.android\.material\.materialswitch\.MaterialSwitch\b[^>]*?(/?)>""")
                    .findAll(text)
                    .mapNotNull { match ->
                        val tag = match.value
                        val selfClosing = match.groupValues[1] == "/"
                        val id = Regex("""android:id="@\+?id/([A-Za-z_][A-Za-z0-9_]*)"""")
                            .find(tag)
                            ?.groupValues
                            ?.get(1)
                        if (id == null) return@mapNotNull null
                        val named = Regex("""android:(?:text|contentDescription)="""").containsMatchIn(tag) ||
                            id in labels
                        if (named) null else "${file.name}: switch $id carries no label"
                    }
            }
            .orEmpty()

        assertTrue(
            "every MaterialSwitch must be named; unlabelled: $offenders",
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