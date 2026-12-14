package go.ninerouter.app

import android.os.Looper
import androidx.fragment.app.FragmentActivity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * How many restarts one staged binary buys.
 *
 * updateBinary used to call GatewayService.restart twice for the one staged
 * binary: once on the stagedBinaryAftermath decision and once left over on
 * `outcome.isSuccess`. The second command killed the child the first had just
 * started, cutting the in-flight requests and SQLite writes the restart was
 * meant to preserve — the operator's staged update took the gateway down.
 *
 * The effects (the download, the exec of the staged file) need a device; the
 * count does not, so the staged outcome is handed to the fragment's own path
 * and the restarts are read off the shadow application, the way
 * MergeIntoActiveOrderTest reads the stop and the start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StagedBinaryRestartCountTest {

    /** The actions [GatewayService] was asked to perform, in order. */
    private fun startedActions(): List<String> =
        shadowOf(RuntimeEnvironment.getApplication()).getAllStartedServices()
            .mapNotNull { it.action }

    /** A binary-only release, as the update feed reports one. */
    private fun aBinaryOnly(): UpdateCheck.BinaryOnly =
        UpdateCheck.BinaryOnly(
            version = "v9.9.9",
            downloadUrl = "https://github.com/9router-go/android/releases/download/v9.9.9/9router-go-linux-arm64",
            sizeBytes = 0L,
        )

    /** The staged file the download would have produced. */
    private fun aStagedFile(): File =
        File(RuntimeEnvironment.getApplication().filesDir, "bin/lib9router.so")
            .apply {
                parentFile?.mkdirs()
                writeText("staged binary bytes")
            }

    private fun withSettings(body: (SettingsFragment) -> Unit) {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = SettingsFragment()
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment, "settings")
            .commitNowAllowingStateLoss()
        body(fragment)
        controller.pause().stop().destroy()
    }

    @Test
    fun `one staged binary restarts the gateway once`() {
        withSettings { fragment ->
            val before = startedActions().size

            fragment.applyStagedBinaryForTest(aBinaryOnly(), Result.success(aStagedFile()))
            // The launch runs on the main dispatcher, which the paused looper
            // has not run yet.
            shadowOf(Looper.getMainLooper()).idle()

            val restarts = startedActions().drop(before)
                .filter { it == GatewayService.ACTION_RESTART }
            assertEquals(
                "one staged binary asked for ${restarts.size} restarts",
                1,
                restarts.size,
            )
        }
    }

    @Test
    fun `a failed download restarts nothing`() {
        withSettings { fragment ->
            val before = startedActions().size

            fragment.applyStagedBinaryForTest(
                aBinaryOnly(),
                Result.failure(java.io.IOException("release published no checksum")),
            )
            shadowOf(Looper.getMainLooper()).idle()

            val restarts = startedActions().drop(before)
                .filter { it == GatewayService.ACTION_RESTART }
            assertTrue(
                "a failed download still restarted the gateway: $restarts",
                restarts.isEmpty(),
            )
        }
    }
}