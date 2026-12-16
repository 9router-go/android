package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every close control in a layout names the close action for a screen reader.
 *
 * A close button whose label names the dialog instead of the dismissal -
 * the donate modal's `donate_close` carried `@string/donate_title`, so
 * TalkBack announced "Support 9router-go" for the button that dismisses the
 * modal - leaves the gesture guessable only by its icon. Every other close
 * control already names itself (`changelog_close` and the two text buttons
 * all resolve to "Close"/"Cancel"), and this scan keeps the next
 * mislabelled one from shipping.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloseButtonLabelScanTest {

    @Test
    fun `every close button names the close action`() {
        val module = moduleDir()
        val strings = stringValues(File(module, "src/main/res/values/strings.xml"))
        val offenders = File(module, "src/main/res/layout")
            .listFiles { file -> file.extension == "xml" }
            ?.sortedBy { it.name }
            ?.flatMap { file ->
                Regex("""<[A-Za-z][^>]*android:id="@\+?id/[A-Za-z_][A-Za-z0-9_]*_close"[^>]*>""")
                    .findAll(file.readText())
                    .mapNotNull { match ->
                        val tag = match.value
                        val id = Regex("""android:id="@\+?id/([A-Za-z_][A-Za-z0-9_]*)"""")
                            .find(tag)!!
                            .groupValues[1]
                        val ref = Regex("""android:(?:contentDescription|text)="@string/([A-Za-z_][A-Za-z0-9_]*)"""")
                            .find(tag)
                            ?.groupValues
                            ?.get(1)
                        val label = ref?.let { strings[it] }
                        val closes = label != null &&
                            Regex("""(?i)\b(close|cancel)\b""").containsMatchIn(label)
                        if (closes) null
                        else "${file.name}: $id announces \"${label ?: "nothing"}\", not a close label"
                    }
            }
            .orEmpty()

        assertTrue(
            "every *_close control must be named by a close/cancel string; offenders: $offenders",
            offenders.isEmpty(),
        )
    }

    /** name -> default-locale value, read from the default strings.xml. */
    private fun stringValues(file: File): Map<String, String> =
        Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(file.readText())
            .associate { it.groupValues[1] to it.groupValues[2].trim() }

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