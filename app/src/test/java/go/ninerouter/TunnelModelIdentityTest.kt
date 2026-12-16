package go.ninerouter.app

import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the app reads back out of the gateway's own `tunnel/state.json`.
 *
 * The gateway owns that file and its `shortId`: a buyer was handed
 * `https://r<shortId>.abc-tunnel.us` and that address only resolves while the
 * app keeps serving the id the gateway already holds. An id the app's own
 * validator happens to reject — too short today, a new shape tomorrow — is
 * still *the gateway's identity*, and a read that answers "no tunnel" for it
 * invites the caller to mint a second id over a live one, silently moving a
 * buyer's public address. Only a genuinely absent file is "no tunnel".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TunnelModelIdentityTest {

    private fun context(): android.content.Context =
        ApplicationProvider.getApplicationContext()

    /** A data directory carrying [stateJson] as the gateway's state.json. */
    private fun dataDirWith(stateJson: String): File {
        val dir = File(context().cacheDir, "tunnel-identity-${System.nanoTime()}").apply { mkdirs() }
        File(File(dir, "tunnel").apply { mkdirs() }, "state.json").writeText(stateJson)
        return dir
    }

    @Test
    fun `a shortId the app's length rule rejects is still the gateway's identity`() {
        val dir = dataDirWith(
            """{"shortId":"ab","tunnelUrl":"https://x.trycloudflare.com","rotatedAt":"2026-12-05T02:00:00Z"}"""
        )

        val model = TunnelModelConfig(context()).tunnel(dir.absolutePath)

        // Not "no tunnel": the read keeps the id the file carries, so a
        // caller cannot mint a second one over it.
        assertEquals("ab", model?.shortId)
        assertEquals("https://x.trycloudflare.com", model?.tunnelUrl)

        dir.deleteRecursively()
    }

    @Test
    fun `only a genuinely absent state file reads as no tunnel`() {
        val dir = File(context().cacheDir, "tunnel-identity-${System.nanoTime()}").apply { mkdirs() }

        assertNull(TunnelModelConfig(context()).tunnel(dir.absolutePath))

        dir.deleteRecursively()
    }

    @Test
    fun `an id the app's validator accepts still reads back unchanged`() {
        val dir = dataDirWith("""{"shortId":"abc123","tunnelUrl":"https://x.trycloudflare.com"}""")

        val model = TunnelModelConfig(context()).tunnel(dir.absolutePath)

        assertEquals("abc123", model?.shortId)
        assertEquals("https://rabc123.abc-tunnel.us", model?.publicUrl)

        dir.deleteRecursively()
    }
}