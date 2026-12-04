package go.ninerouter.app

import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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
}