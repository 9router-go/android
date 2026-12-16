package go.ninerouter.app

import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The About screen's gateway row names the release the next start runs.
 *
 * A binary-only update replaces the file the gateway runs without touching
 * the APK, so `BuildConfig.GATEWAY_VERSION` keeps reporting the bundled
 * release and an operator concludes the update did nothing. The staged
 * release lives in the sidecar [GatewayBinaryStage] writes, and the row must
 * show it - marked - while one exists, and the bundled version when none
 * does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AboutFragmentTest {

    private fun context() = RuntimeEnvironment.getApplication()

    /** Launches the About screen on a host activity and returns its version row. */
    private fun aboutGatewayVersion(): TextView {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = AboutFragment()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "about")
            .commitNowAllowingStateLoss()
        return fragment.requireView().findViewById(R.id.about_gateway_version)
    }

    @Test
    fun `a staged gateway version is shown marked as staged`() {
        val downloaded = File.createTempFile("gateway", ".bin").apply { writeBytes(ByteArray(8)) }
        GatewayBinaryStage.stage(context(), downloaded, "v1.9.18-exp.7")

        assertEquals("v1.9.18-exp.7 (staged)", aboutGatewayVersion().text.toString())
    }

    @Test
    fun `with no staged copy the bundled version shows unmarked`() {
        assertEquals(BuildConfig.GATEWAY_VERSION, aboutGatewayVersion().text.toString())
    }

    /**
     * The two source rows name the address they open.
     *
     * The Source card draws one bar per row and both arrived empty: the
     * layout declares no android:text and onCreateView only attaches a
     * listener, so the operator saw two blank rows and learned where the
     * tap goes only after taking it.
     */
    @Test
    fun `the source rows name the address they open`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = AboutFragment()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "about")
            .commitNowAllowingStateLoss()

        val view = fragment.requireView()
        assertEquals(
            AboutFragment.WIKI_URL,
            view.findViewById<TextView>(R.id.about_url_docs).text.toString(),
        )
        assertEquals(
            AboutFragment.REPO_URL,
            view.findViewById<TextView>(R.id.about_url_repo).text.toString(),
        )
    }

    /**
     * The two link rows survive a device with nothing handling ACTION_VIEW.
     *
     * Both rows fired `startActivity` bare, while the identical action in
     * DonateDialog was wrapped: on a browser-disabled work profile or a
     * stripped ROM nothing resolves the intent, the tap throws
     * ActivityNotFoundException and takes the app down. The rows now open
     * through the same guard, so a shadow PackageManager that resolves no
     * VIEW handler is a tap that does nothing rather than a crash.
     */
    @Test
    fun `the link rows do not crash when nothing handles a VIEW intent`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = AboutFragment()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "about")
            .commitNowAllowingStateLoss()
        // The manifest has no VIEW-handling activity, and with Robolectric's
        // activity check on a startActivity for an unresolvable intent throws
        // exactly what the device does.
        shadowOf(RuntimeEnvironment.getApplication()).checkActivities(true)
        shadowOf(controller.get().packageManager).setResolveInfosForIntent(
            android.content.Intent(
                android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse("https://example.invalid"),
            ),
            emptyList(),
        )

        fragment.requireView().findViewById<TextView>(R.id.about_url_docs).performClick()
        fragment.requireView().findViewById<TextView>(R.id.about_url_repo).performClick()

        controller.pause().stop().destroy()
    }

    /**
     * The up-to-date gateway row links nowhere, so it must not ripple.
     *
     * The layout draws the row with `selectableItemBackground` for the tap
     * that opens Settings, but the click listener is attached only in the
     * hasNewer branch — so 'Gateway up to date' promised a tap that does
     * nothing. The row carries no listener and no ripple in that state.
     */
    @Test
    fun `an up-to-date row is not tappable`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = AboutFragment()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "about")
            .commitNowAllowingStateLoss()

        fragment.showGatewayUpdate(
            GatewayVersion(currentVersion = "v1.9.18", latestVersion = "v1.9.18", hasUpdate = false),
        )

        val row = fragment.requireView().findViewById<TextView>(R.id.about_gateway_update)
        assertFalse(row.isClickable)
        assertNull(row.background)
    }
}