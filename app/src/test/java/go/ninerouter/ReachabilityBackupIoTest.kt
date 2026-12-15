package go.ninerouter.app

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.appcompat.view.ContextThemeWrapper
import androidx.fragment.app.FragmentActivity
import go.ninerouter.app.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Which thread the export and the import of a tunnel backup run on.
 *
 * `onExportPicked` and `onImportPicked` call
 * `host.contentResolver.openOutputStream/openInputStream` directly on the
 * section's scope, which is the view's own `lifecycleScope` -
 * `Dispatchers.Main`. The resolver is a binder round-trip to whatever
 * document provider the picker handed the fragment: on an SD card or a network
 * share it blocks for seconds, on the UI thread, in the one screen state no
 * other view path in this codebase touches IO in. The streams must be opened
 * and read off the main thread.
 *
 * The streams are placeholders that record `Looper.myLooper()` on first use,
 * registered against the shadow content resolver, so the thread the first
 * byte moved on is observed rather than inferred.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReachabilityBackupIoTest {

    /** The tunnel client the test drives: no read ever reaches a gateway. */
    private class FakeTunnelApi(context: Context) : TunnelApiClient(context) {
        override suspend fun status(): TunnelStatus =
            TunnelStatus(enabled = false, running = false)

        override suspend fun enable(
            token: String,
            shortId: String,
            customDomain: String,
            cfApiToken: String,
            cfAccountId: String,
            cfZone: String,
        ): Result = CompletableDeferred<Result>().await()

        override suspend fun tailscaleCheck(): TailscaleState =
            TailscaleState(
                installed = false,
                loggedIn = false,
                tunnelUrl = "",
                reachable = false,
            )
    }

    /**
     * A section over the layout it paints, on the scope the fragment hands it
     * - the same wiring [ReachabilityStartLabelTest] uses.
     */
    private fun section(host: FragmentActivity): ReachabilitySection {
        val root = android.view.LayoutInflater.from(
            ContextThemeWrapper(host, R.style.AppTheme),
        ).inflate(R.layout.view_reachability, null)
        return ReachabilitySection(
            host = host,
            // Main.immediate, which is what a lifecycleScope dispatches to
            // under Robolectric: a pre-fix run reads on exactly the thread the
            // fix is supposed to leave.
            scope = CoroutineScope(Dispatchers.Main.immediate),
            root = root,
            api = FakeTunnelApi(host),
        )
    }

    /** Runs the main looper until [done] holds; see MergeIntoActiveOrderTest. */
    private fun idleUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!done()) Thread.sleep(5)
        }
    }

    /** A stream that records the looper of its first read. */
    private class RecordingInputStream : java.io.InputStream() {
        val read = AtomicBoolean(false)
        val onLooper = AtomicReference<Looper?>(null)
        override fun read(): Int {
            if (read.compareAndSet(false, true)) onLooper.set(Looper.myLooper())
            return -1
        }
    }

    /** A stream that records the looper of its first write. */
    private class RecordingOutputStream : OutputStream() {
        val wrote = AtomicBoolean(false)
        val onLooper = AtomicReference<Looper?>(null)
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (wrote.compareAndSet(false, true)) onLooper.set(Looper.myLooper())
        }
        override fun write(b: Int) = Unit
    }

    /**
     * The defect: the import's first read ran on the main thread, the binder
     * round-trip and all.
     */
    @Test
    fun `the import read runs off the main thread`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val host = controller.get()
        val section = section(host)
        val uri = Uri.parse("content://go.ninerouter.app/backup.json")
        val stream = RecordingInputStream()
        shadowOf(host.contentResolver).registerInputStream(uri, stream)

        section.onImportPicked(uri)
        idleUntil { stream.read.get() }

        assertTrue("the import never read the stream it was handed", stream.read.get())
        assertTrue(
            "the import read ran on the main looper: ${stream.onLooper.get()}",
            stream.onLooper.get() !== Looper.getMainLooper(),
        )
        controller.pause().stop().destroy()
    }

    /**
     * The same binder round-trip on the export path: openOutputStream blocks
     * the main thread exactly as the read does.
     */
    @Test
    fun `the export write runs off the main thread`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val host = controller.get()
        val section = section(host)
        val uri = Uri.parse("content://go.ninerouter.app/backup.json")
        val stream = RecordingOutputStream()
        shadowOf(host.contentResolver).registerOutputStream(uri, stream)

        section.onExportPicked(uri)
        idleUntil { stream.wrote.get() }

        assertTrue("the export never wrote the stream it was handed", stream.wrote.get())
        assertTrue(
            "the export write ran on the main looper: ${stream.onLooper.get()}",
            stream.onLooper.get() !== Looper.getMainLooper(),
        )
        controller.pause().stop().destroy()
    }
}