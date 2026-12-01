package go.ninerouter.app

import android.graphics.Color
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.color.MaterialColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The colours the Home verb buttons and the settings checkboxes actually
 * resolve to, asserted from the resource layer rather than a screenshot.
 *
 * A screenshot could not prove these. The verb pair draws identically when
 * the stop button's fill is hidden behind Material's own tint, and a checked
 * box reads as another product's accent when the checked tint falls back to
 * Material's default. Both only show up measured.
 *
 * WCAG 2.2 SC 1.4.3 (text) is 4.5:1 for the verb labels: 14sp bold is under
 * the 18.66px bold threshold that would drop it to 3:1. SC 1.4.11 (non-text)
 * is 3:1, which is the floor for a checkbox's own check mark.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HomeVerbContrastTest {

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

    private fun themed() = ContextThemeWrapper(
        RuntimeEnvironment.getApplication(),
        R.style.AppTheme,
    )

    /**
     * The fill the operator sees on a verb button.
     *
     * Held as colour resources rather than inlined in the selectors so this
     * test can read them deterministically. A StateListDrawable renders
     * nothing measurable under Robolectric, and a device screenshot could not
     * be captured reliably at all.
     */
    private fun fillOf(resId: Int): Int = themed().getColor(resId)

    @Test
    fun `run and stop are separable by fill colour`() {
        val run = fillOf(R.color.button_primary)
        val stop = fillOf(R.color.button_stop)
        assertNotEquals(
            "the verb buttons share one fill: stop is a mis-tap away",
            run, stop,
        )
        // Stop has to be the error red, not a second terracotta. Both are warm
        // reds, so "they differ" is not the interesting claim: the point is
        // that the destructive verb is the darker, bluer of the two, which is
        // what keeps it from reading as the same block as run.
        assertTrue(
            "stop fill #${Integer.toHexString(stop)} is not darker than " +
                "run #${Integer.toHexString(run)}",
            contrast(Color.WHITE, stop) > contrast(Color.WHITE, run),
        )
    }

    @Test
    fun `run button label clears WCAG AA on its fill`() {
        val fill = fillOf(R.color.button_primary)
        val ratio = contrast(Color.WHITE, fill)
        assertTrue(
            "primary button label ${"%.2f".format(ratio)}:1 on " +
                "#${Integer.toHexString(fill)}, needs 4.5:1",
            ratio >= 4.5,
        )
    }

    @Test
    fun `checked controls resolve to the product accent, not Material's default`() {
        // A plain CheckBox, RadioButton, and a Switch's unchecked track resolve
        // from `colorSecondary`. Left unset, Material substitutes its own
        // default, a lavender that belongs to no palette here and measured
        // #CCC2DC on device - the screen read as two different products.
        val context = themed()
        val secondary = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorSecondary,
            Color.MAGENTA,
        )
        val primary = MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorPrimary,
            Color.MAGENTA,
        )
        assertEquals(
            "colorSecondary must match the accent, or checked controls are off-palette",
            "#${Integer.toHexString(primary)}",
            "#${Integer.toHexString(secondary)}",
        )
        // A filled box is a non-text graphic, so 3:1 is the floor for the mark.
        assertTrue(
            "check mark ${"%.2f".format(contrast(Color.WHITE, secondary))}:1 on its own fill",
            contrast(Color.WHITE, secondary) >= 3.0,
        )
    }
}
