package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a total upstream failure leaves behind.
 *
 * The forwarder's contract with the tunnel is a byte array or nothing: a
 * lookup every resolver refused answers nothing, and the caller retries. What
 * nothing used to *not* carry was any account of why — [DnsProxy] swallowed
 * each timeout and IO error into a bare `null`, so a tunnel that died on the
 * SRV lookup left no line anywhere naming the failure, which is the one
 * diagnostic the class doc promises.
 *
 * The warning is written once, when the last upstream fails, and names the
 * upstream tried and the throwable it gave. A hundred queries against a dead
 * nameserver then produce a hundred lines, all identical — the price of a
 * forwarder that has no state to rate-limit from, and the reason the line is
 * one per query rather than one per failure per upstream.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DnsProxyLogTest {

    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()

    /** A query of the size the header check needs: twelve zero bytes. */
    private val query = ByteArray(12)

    @Test
    fun `a total upstream failure writes the warning to app log`() {
        val log = AppLog.logFile(app.filesDir).apply {
            AppLog.install(app.filesDir)
            delete()
            if (!exists()) createNewFile()
        }

        // A port this test binds and closes, so nothing answers on it: the
        // closed upstream is the defect's own state. The shortened budget is
        // the constructor seam — the production 4 s would make this test wait
        // out the production default for nothing.
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val deadPort = closed.localPort
        closed.close()
        val proxy = DnsProxy(
            listOf(InetSocketAddress(InetAddress.getByName("127.0.0.1"), deadPort)),
            timeoutMs = 50,
        )

        val answer = proxy.resolve(query)

        // Still nothing — the fix did not change the verdict, only what is
        // written beside it.
        assertNull("a closed upstream answers nothing", answer)
        val lines = log.readLines()
        assertTrue(
            "app.log must name the upstream that failed: $lines",
            lines.any { it.contains("DnsProxy") && it.contains(":$deadPort") },
        )
        log.delete()
    }
}