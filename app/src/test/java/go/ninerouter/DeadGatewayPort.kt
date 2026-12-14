package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Pins [GatewayConfig] to a loopback port nothing listens on, and hands the
 * port back so a caller can assert it landed.
 *
 * [HomeFragment.onViewCreated] fires its whole load stack through
 * [ApiClient], whose base URL resolves from [GatewayConfig] every call — so a
 * test that attaches the fragment without pinning the config dials whatever the
 * default points at: `127.0.0.1:20130`, the gateway a developer happens to be
 * running. The suite then paints production keys and usage into a test, or
 * silently takes the connection-refused path in CI. Neither is deterministic.
 *
 * The port is bound and closed rather than invented: [ServerSocket] with
 * backlog 0 refuses the dial at once, so every load fails fast instead of
 * waiting out a timeout, and a port the OS hands out is one no other listener
 * on the machine can already hold.
 */
internal fun pinGatewayToDeadLoopbackPort(): Int {
    val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val dead = closed.localPort
    closed.close()
    GatewayConfig(ApplicationProvider.getApplicationContext()).apply {
        host = "127.0.0.1"
        port = dead.toString()
    }
    return dead
}

/**
 * The port the app's own preferences now hold, which is what every client will
 * dial. A caller asserts this equals what [pinGatewayToDeadLoopbackPort]
 * returned, because the config is the only thing standing between a test
 * attach and the developer's gateway.
 */
internal fun pinnedGatewayPort(): Int =
    GatewayConfig(ApplicationProvider.getApplicationContext()).portOrDefault()