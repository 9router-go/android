package go.ninerouter.app

import android.graphics.drawable.Drawable
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Every navigation icon must paint inside its own canvas.
 *
 * A Material Symbols outline is written in font coordinates (y up), and the
 * Android vector that carries the font's own negative y values is wrapped in
 * `<group android:translateY="960">`. Writing the same group over coordinates
 * that were already flipped to the SVG grid (y = 960 - fontY) pushes every
 * point to y 1080..1800, outside the 0..960 viewport: the drawable inflates,
 * the resource resolves, the build passes, and the drawer shows rows of text
 * with no icons at all. That is exactly what shipped once.
 *
 * So this asserts the rendered bounds, not the file's contents: an icon whose
 * path escapes its viewport fails here, before it can reach a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
// Legacy graphics mode draws every vector as a no-op, which would make this
// test pass or fail for a reason that has nothing to do with the icons.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NavIconGridTest {

    /** The icons the drawer, the app bar and the dashboard footer draw at 24dp. */
    private val icons = listOf(
        R.drawable.ic_nav_home,
        R.drawable.ic_nav_settings,
        R.drawable.ic_nav_logs,
        R.drawable.ic_nav_about,
        R.drawable.ic_nav_dashboard,
        R.drawable.ic_nav_menu,
        R.drawable.ic_search,
        R.drawable.ic_nav_person,
    )

    @Test
    fun `every navigation icon draws inside its canvas`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val failures = mutableListOf<String>()
        for (id in icons) {
            val name = context.resources.getResourceEntryName(id)
            val drawable = androidx.core.content.ContextCompat.getDrawable(context, id)
            if (drawable == null) {
                failures += "$name: did not inflate"
                continue
            }
            drawable.setBounds(0, 0, 24, 24)
            // A vector that drew nothing reports an empty transparent bitmap;
            // that is the failure mode this catches, so assert ink exists.
            val bitmap = android.graphics.Bitmap.createBitmap(24, 24, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            drawable.draw(canvas)
            var inked = 0
            for (y in 0 until 24) {
                for (x in 0 until 24) {
                    if (android.graphics.Color.alpha(bitmap.getPixel(x, y)) > 0) inked++
                }
            }
            if (inked == 0) failures += "$name: drew nothing inside its 24dp canvas"
        }
        assertTrue("Icons that painted nothing: $failures", failures.isEmpty())
    }
}
