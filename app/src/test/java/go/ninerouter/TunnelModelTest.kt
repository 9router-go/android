package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the app writes into the gateway's own `tunnel/state.json`.
 *
 * The gateway owns that file: `LoadState` unmarshals the whole struct, and a
 * field of the wrong type (a number where the gateway writes an RFC3339
 * string) fails the whole unmarshal — the gateway then sees *no state at all*,
 * mints a new shortId, and a buyer's public URL stops resolving. A write that
 * drops the gateway's other fields does the same through the back door.
 *
 * These pin the contract: the app's three fields go into the JSON the gateway
 * already has, and `rotatedAt` travels as the string the gateway reads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TunnelModelTest {

    /** A state.json exactly as the gateway writes it: six fields, string time. */
    private val gatewayState =
        """{"shortId":"abc123","tunnelUrl":"https://x.trycloudflare.com",""" +
        """"rotatedAt":"2026-12-05T02:00:00Z",""" +
        """"previousUrl":"https://old.trycloudflare.com","mode":"quick"}"""

    @Test
    fun `the gateway's own state survives the app's save`() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = File(app.cacheDir, "tunnel-model-${System.nanoTime()}").apply { mkdirs() }
        val tunnelDir = File(dir, "tunnel").apply { mkdirs() }
        val state = File(tunnelDir, "state.json").apply { writeText(gatewayState) }

        val cfg = TunnelModelConfig(app)
        val model = cfg.tunnel(dir.absolutePath)!!
        cfg.save(dir.absolutePath, model)

        val after = JSONObject(state.readText())
        // The gateway's fields, not overwritten by a three-field document.
        assertEquals("https://old.trycloudflare.com", after.getString("previousUrl"))
        assertEquals("quick", after.getString("mode"))
        // The gateway's time.Time reads this as a string, not a number.
        assertEquals("2026-12-05T02:00:00Z", after.getString("rotatedAt"))

        // And the model reads back what the file now carries.
        assertEquals(model, cfg.tunnel(dir.absolutePath))

        dir.deleteRecursively()
    }
}