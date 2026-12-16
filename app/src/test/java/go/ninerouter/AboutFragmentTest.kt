package go.ninerouter.app

import android.os.Looper
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    /**
     * The version read is dropped when the fragment's view is gone.
     *
     * The rotation window: the two reads are in flight when the operator
     * rotates, the view the paint lands on is destroyed, and the coroutine
     * behind the read is view-scoped — so nothing paints a dead card. This
     * drives exactly that shape with both reads held on a listener until the
     * activity is gone: the answer must not reach `requireView()`.
     */
    @Test
    fun `the version read is dropped when the view is gone`() {
        val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val gate = CountDownLatch(1)
        val accepted = AtomicInteger(0)
        val answering = Executors.newSingleThreadExecutor()
        answering.submit {
            val version = listener.accept()
            accepted.incrementAndGet()
            // Hold both answers until the activity is destroyed, so the
            // reads land after the view they paint into went away.
            gate.await(2, TimeUnit.SECONDS)
            answer(version)
            answer(listener.accept())
        }
        GatewayConfig(context()).apply {
            host = "127.0.0.1"
            port = listener.localPort.toString()
        }
        try {
            val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
            val fragment = AboutFragment()
            controller.get().supportFragmentManager.beginTransaction()
                .add(android.R.id.content, fragment, "about")
                .commitNowAllowingStateLoss()

            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && accepted.get() == 0) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(25)
            }

            // The rotation: the view goes away before either read lands.
            controller.pause().stop().destroy()
            gate.countDown()
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            listener.close()
            answering.shutdownNow()
        }
    }

    /** Answers one held request with an empty JSON object and closes. */
    private fun answer(socket: java.net.Socket) {
        socket.getOutputStream().write(
            (
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                ).toByteArray(),
        )
        socket.close()
    }

    /**
     * The version read's guard asks the fragment's own view, not the
     * parameter.
     *
     * `if (view == null)` on the `onViewCreated` parameter can never fire -
     * the parameter is non-null by contract — so the guard it looks like is
     * dead, and the read it protects paints through `requireView()` the
     * moment the fragment outlives its view. `getView()` is the question
     * that answers it.
     */
    @Test
    fun `the view read guards the fragment's own view, not the parameter`() {
        val source = File(moduleDir(), "src/main/java/go/ninerouter/AboutFragment.kt").readText()

        assertTrue(
            "the read's guard must not compare the onViewCreated parameter " +
                "(it is never null): found ${Regex("""if\s*\(view\s*==\s*null\)""").find(source)?.value}",
            Regex("""if\s*\(view\s*==\s*null\)""").containsMatchIn(source).not(),
        )
        assertTrue(
            "the read's guard must ask the fragment's own view or attachment",
            Regex("""if\s*\((!isAdded|getView\(\)\s*==\s*null)\)\s*return@launch""")
                .containsMatchIn(source),
        )
    }

    /** The module directory, found by walking up to the source tree. */
    private fun moduleDir(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/java/go/ninerouter").isDirectory) {
            dir = dir.parentFile
        }
        return dir
            ?: error("cannot find the module tree from ${File("").absolutePath}")
    }
}