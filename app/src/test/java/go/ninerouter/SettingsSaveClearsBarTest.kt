package go.ninerouter.app

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The dashboard form's Save bar clears once the gateway has taken the change.
 *
 * The bar's contract is "something differs from the gateway" — it appears on a
 * toggle ([SaveBarVisibilityTest] pins that half) and it has to disappear on a
 * successful save, because the gateway's answer *is* the new baseline. The
 * success path only reassigned [DashboardSettingsSection]'s working copy and
 * never re-snapshotted [initials], so every editor kept comparing against the
 * pre-edit values: the bar stayed up after each successful save, offering to
 * write a delta that had just been written, and it stayed up until a reload
 * threw the edits away. `save()`'s own comment promised the opposite.
 *
 * A raw loopback [ServerSocket], the way DashboardAuthClientRotateTest does
 * it: the module has no mock-web-server dependency, and the claim here is
 * about what a 200 on the settings route leaves on screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsSaveClearsBarTest {
    private lateinit var server: ServerSocket
    private lateinit var executor: java.util.concurrent.ExecutorService
    private var acceptLoop = true

    @Before
    fun startServer() {
        executor = Executors.newSingleThreadExecutor()
        server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        acceptLoop = true
        executor.execute {
            while (acceptLoop) {
                val conn = try {
                    server.accept()
                } catch (_: Exception) {
                    return@execute
                }
                conn.use { sock ->
                    drain(sock)
                    // The gateway's settings write answers the stored row.
                    val reply = """{"requireLogin":true,"requireApiKey":true}"""
                    sock.getOutputStream().write(
                        ("HTTP/1.1 200 X\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: ${reply.length}\r\n" +
                            "Connection: close\r\n\r\n" + reply).toByteArray(),
                    )
                }
            }
        }
    }

    @After
    fun stopServer() {
        acceptLoop = false
        server.close()
        executor.shutdownNow()
    }

    private val port: Int get() = server.localPort

    private fun drain(sock: Socket) {
        val inb = sock.getInputStream()
        val buf = StringBuilder()
        while (!buf.contains("\r\n\r\n")) {
            val c = inb.read()
            if (c < 0) break
            buf.append(c.toChar())
        }
    }

    /** Points the app's own gateway config at the fixture server. */
    private fun pointSettingsAtFixture() {
        // GatewayConfig holds the port in the "gateway_config" prefs, which is
        // what ApiClient resolves per call — the same knob the Settings screen
        // writes, so the section talks to the fixture with no second code path.
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("gateway_config", Context.MODE_PRIVATE)
            .edit()
            .putString("port", port.toString())
            .commit()
    }

    private fun section(): DashboardSettingsSection {
        // A themed context: the MaterialSwitch the form's rows carry requires
        // an AppCompat theme, the same wrapper RequestDetailsSectionTest uses.
        val context = androidx.appcompat.view.ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.AppTheme,
        )
        return DashboardSettingsSection(
            context,
            CoroutineScope(Dispatchers.Unconfined),
            DashboardSettingsStore(ApiClient(context)),
            LinearLayout(context),
            LinearLayout(context),
        )
    }

    @Test
    fun `a successful save clears the save bar`() {
        pointSettingsAtFixture()
        val section = section()
        section.showForTest(DashboardSettings(requireLogin = true, requireApiKey = false))

        val apiKeySwitch = section.checkboxes.first { !it.isChecked }
        assertEquals("the fixture row starts unswitched", false, apiKeySwitch.isChecked)
        apiKeySwitch.isChecked = true
        assertEquals(
            "the toggle must claim a pending change",
            View.VISIBLE,
            section.saveBarVisibility(),
        )

        section.save()
        // The write is an IO round trip on the section's own scope; poll it.
        var waited = 0
        while (section.saveBarVisibility() == View.VISIBLE && waited < 200) {
            Thread.sleep(10)
            waited++
        }
        assertEquals(
            "after the gateway takes the change the bar has nothing left to offer",
            View.GONE,
            section.saveBarVisibility(),
        )
    }
}