package go.ninerouter.app

import android.os.Looper
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * What the request-detail sheet does when its view is re-created while the
 * fragment is detached — the window a rotation lands in.
 *
 * The sheet read its context inside the IO block, after the `isAdded` guard
 * rather than before it. A detached fragment's lifecycle scope is still live,
 * so the old body entered the IO block anyway and dereferenced the fragment
 * from there: on a fragment whose host is already gone that is the
 * IllegalStateException the guard below exists to prevent, and even when the
 * dereference survives it spends a gateway read on a sheet nobody will see.
 * The context and the guard now sit ahead of the block, so a detached sheet
 * starts no read at all — which is what this pins, through the one observable
 * a read leaves: a connection the listener accepts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RequestDetailSheetDetachTest {

    @Test
    fun `a detached sheet starts no read`() {
        // GatewayConfig is where ApiClient reads its base URL from, so the
        // sheet's read dials this listener and nowhere else. Every accepted
        // connection is one read the sheet started.
        val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val connections = AtomicInteger(0)
        val answering = Executors.newSingleThreadExecutor()
        answering.submit {
            while (true) {
                val socket = try {
                    listener.accept()
                } catch (closed: Exception) {
                    return@submit
                }
                connections.incrementAndGet()
                // Answer with a body the client maps to "no detail": the read
                // completes fast instead of holding the coroutine open.
                socket.getOutputStream().write(
                    (
                        "HTTP/1.1 500 Internal Server Error\r\n" +
                            "Content-Length: 2\r\nConnection: close\r\n\r\n{}"
                        ).toByteArray(),
                )
                socket.close()
            }
        }
        GatewayConfig(RuntimeEnvironment.getApplication()).apply {
            host = "127.0.0.1"
            port = listener.localPort.toString()
        }

        val controller = Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java)
            .setup()
        val sheet = RequestDetailSheet.new("req-1")
        controller.get().supportFragmentManager.beginTransaction()
            .add(android.R.id.content, sheet, "sheet")
            .commitNowAllowingStateLoss()

        // The first read is the attached one: wait for it to land before the
        // fragment loses its host, so the only read that can follow is the one
        // the detached re-creation causes.
        awaitIdleUntil { connections.get() >= 1 }
        assertEquals("the attached sheet must have started its read", 1, connections.get())

        // The rotation's detach: the fragment keeps its state, its scope is
        // still live, and isAdded is now false.
        controller.get().supportFragmentManager.beginTransaction()
            .detach(sheet)
            .commitNowAllowingStateLoss()
        awaitIdleUntil { !sheet.isAdded }

        // The sheet's view re-created on the detached fragment: onViewCreated
        // runs again, which is where the read is launched.
        val view = android.view.LayoutInflater.from(controller.get())
            .inflate(R.layout.dialog_request_detail, null, false)
        sheet.onViewCreated(view, null)
        shadowOf(Looper.getMainLooper()).idle()

        // Give a read started anyway time to dial, then hold the verdict: a
        // detached sheet must start nothing.
        var settled = 1
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(100)
            settled = connections.get()
        }
        listener.close()
        answering.shutdownNow()
        controller.pause().stop().destroy()
        assertEquals(
            "a detached sheet must not start a read; connections=$settled",
            1,
            settled,
        )
    }

    /** Pumps the main looper until [condition] holds or the patience runs out. */
    private fun awaitIdleUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }
}