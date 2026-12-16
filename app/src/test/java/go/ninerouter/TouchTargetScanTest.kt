package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The touch-target floor: a tappable control is at least 48dp on its
 * smallest axis - the minimum Android's accessibility guidelines name and
 * the floor HomeLayoutTest already pins for Home's rows.
 *
 * The Logs screen's action bar ships its three verbs - Export, Share and
 * the destructive Clear - under that floor, and the dashboard's browser
 * bar ships Back, Forward and the App-exit button at 44dp - both scans
 * name them until they meet it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TouchTargetScanTest {

    @Test
    fun `the log action bar meets the 48dp floor`() {
        val layout = File(moduleDir(), "src/main/res/layout/fragment_logs.xml")
        val text = layout.readText()

        val seen = mutableListOf<String>()
        val offenders = mutableListOf<String>()
        Regex("""<LinearLayout\b[^>]*>""").findAll(text).forEach { match ->
            val tag = match.value
            val id = Regex("""android:id="@\+id/(log_action_[a-z]+)"""").find(tag)
                ?.groupValues?.get(1) ?: return@forEach
            seen += id
            val height = Regex("""android:layout_height="(\d+)dp"""").find(tag)
                ?.groupValues?.get(1)?.toIntOrNull()
            if (height == null || height < MIN_TARGET_DP) {
                offenders += "$id is ${height ?: "not a dp literal"}dp"
            }
        }

        assertEquals(LOG_ACTION_IDS, seen.sorted())
        assertTrue(
            "under the ${MIN_TARGET_DP}dp touch floor: ${offenders.sorted()}",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `the browser bar meets the 48dp floor`() {
        val layout = File(moduleDir(), "src/main/res/layout/view_dashboard_browser_bar.xml")
        val text = Regex("(?s)<!--.*?-->").replace(layout.readText(), "")
        val offenders = Regex("""<[A-Za-z][^>]*>""")
            .findAll(text)
            .map { it.value }
            .filter { tag ->
                tag.contains("?attr/selectableItemBackground") ||
                    Regex("""android:clickable="true"""").containsMatchIn(tag)
            }
            .flatMap { tag ->
                val id = Regex("""android:id="@\+?id/([A-Za-z_][A-Za-z0-9_]*)\"""")
                    .find(tag)?.groupValues?.get(1) ?: "unnamed"
                listOf("layout_width", "layout_height").mapNotNull { attr ->
                    val value = Regex("""android:$attr="([^"]*)"""").find(tag)?.groupValues?.get(1)
                    val dp = Regex("""^(\d+)dp$""").find(value ?: "")?.groupValues?.get(1)?.toIntOrNull()
                    if (dp != null && dp < MIN_TARGET_DP) "$id $attr=$value" else null
                }
            }
            .toList()

        assertTrue(
            "under the ${MIN_TARGET_DP}dp touch floor: ${offenders.sorted()}",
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

    private companion object {
        const val MIN_TARGET_DP = 48
        val LOG_ACTION_IDS = listOf("log_action_clear", "log_action_export", "log_action_share")
    }
}