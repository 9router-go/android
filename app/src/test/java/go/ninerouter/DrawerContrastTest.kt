package go.ninerouter.app

import android.graphics.Color
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.color.MaterialColors
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The drawer's selected row must stay readable in both themes.
 *
 * This pins the one thing the redesign got wrong first: the active label was
 * painted in `colorPrimary` on a pill tinted with `colorPrimary`. The accent is
 * a fill colour, and as ink on its own tint it measured 2.75:1 in light mode
 * and 4.14:1 in dark - both under WCAG AA's 4.5:1 for body text. The label is
 * 14sp regular, not large text, so 4.5:1 is the bar, not 3:1.
 *
 * The fix was a per-theme `colorAccentText` token (darker on light, lighter on
 * dark). A test is what keeps a future "just use colorPrimary" cleanup from
 * silently reintroducing an unreadable row, because nothing about the wrong
 * version looks broken in a screenshot at a glance - it only fails measured.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DrawerContrastTest {

    private fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        val hi = maxOf(la, lb)
        val lo = minOf(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun luminance(color: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.04045) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel(Color.red(color)) +
            0.7152 * channel(Color.green(color)) +
            0.0722 * channel(Color.blue(color))
    }

    /**
     * The pill's fill over the drawer surface: a 15% tint of the accent, which
     * is what bg_drawer_item draws (`#26E56A4A` over `?attr/colorSurface`).
     */
    private fun pillOverSurface(surface: Int, accent: Int): Int =
        Color.argb(
            255,
            (Color.red(accent) * 0.15 + Color.red(surface) * 0.85).toInt(),
            (Color.green(accent) * 0.15 + Color.green(surface) * 0.85).toInt(),
            (Color.blue(accent) * 0.15 + Color.blue(surface) * 0.85).toInt(),
        )

    private fun checkTheme(name: String) {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        val accentText = MaterialColors.getColor(context, R.attr.colorAccentText, Color.GRAY)
        val accent = MaterialColors.getColor(context, com.google.android.material.R.attr.colorPrimary, Color.GRAY)
        val surface = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurface, Color.GRAY)

        val pill = pillOverSurface(surface, accent)
        val ratio = contrast(accentText, pill)
        assertTrue(
            "$name: active row label $ratio:1 on its own pill, needs 4.5:1",
            ratio >= 4.5,
        )
    }

    @Test
    @Config(qualifiers = "notnight")
    fun `the active drawer row is readable in the light theme`() {
        checkTheme("light")
    }

    /**
     * `qualifiers = "night"` is what makes this resolve values-night: naming a
     * border style would not, because there is only one AppTheme style and the
     * night variant is a resource qualifier on it, not a separate style.
     */
    @Test
    @Config(qualifiers = "night")
    fun `the active drawer row is readable in the dark theme`() {
        checkTheme("dark")
    }

    /**
     * A drawer row is at least 48dp tall.
     *
     * This is the floor the first version missed, and it missed it in a way no
     * build or screenshot reports: `<item name="itemMinHeight">48dp</item>` was
     * written into the style, the resource linker accepted it (itemMinHeight is
     * NavigationRailView's attribute, so it is an unknown-but-legal style item
     * for this view), and the rows stayed at a measured 32dp pitch. The height
     * actually comes from the row's own vertical padding around a 24dp icon, so
     * that is what this asserts.
     */
    @Test
    fun `drawer rows meet the 48dp touch target`() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_DrawerNavigation)
        val attrs = context.obtainStyledAttributes(
            null,
            intArrayOf(com.google.android.material.R.attr.itemVerticalPadding, com.google.android.material.R.attr.itemIconSize),
        )
        try {
            val verticalPadding = attrs.getDimensionPixelSize(0, 0)
            val iconSize = attrs.getDimensionPixelSize(1, 0)
            val density = context.resources.displayMetrics.density
            val rowHeightDp = (iconSize + 2 * verticalPadding) / density
            assertTrue(
                "row measures ${'$'}rowHeightDp dp (icon + 2x vertical padding), needs >= 48dp",
                rowHeightDp >= 48f,
            )
        } finally {
            attrs.recycle()
        }
    }

    /**
     * The state row never carries its meaning in the dot alone.
     *
     * Both states must resolve to a non-empty label, because the dot is a
     * colour-only signal and green/red is exactly the pair a colourblind
     * operator cannot separate. An empty string or a missing resource would
     * leave the row as a bare dot — which is what the design avoids.
     */
    @Test
    fun `both drawer states have a word as well as a dot`() {
        val context = RuntimeEnvironment.getApplication()
        for (res in listOf(R.string.drawer_state_running, R.string.drawer_state_stopped)) {
            val text = context.getString(res)
            assertTrue("state label is blank", text.isNotBlank())
        }
        assertTrue(
            "the two states must read differently",
            context.getString(R.string.drawer_state_running) !=
                context.getString(R.string.drawer_state_stopped),
        )
    }
}
