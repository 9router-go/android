package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shape of the hex tokens the token files are written with.
 *
 * `randomHex` formatted through `"%02x".format(it)` per byte, which parses the
 * format string once per byte and constructs a fresh `SecureRandom` - a DRBG
 * re-seed - on every call. Both costs land on the main thread inside the 5 s
 * `startForegroundService` window, because [GatewayService.ensureTokenFiles]
 * is what calls it during a start.
 *
 * The length pin is what a regression to an unpadded `%x` fails: a byte below
 * 0x10 then renders as one character and the string comes up short. It is
 * asserted over repeated draws rather than one, because a single 32-byte draw
 * has no byte under 0x10 about one time in eight.
 */
class RandomHexTest {

    private val hexDigits = ('0'..'9') + ('a'..'f')

    @Test
    fun `16 bytes of hex are 32 lowercase hex characters`() {
        repeat(4) {
            val hex = randomHex(16)
            assertEquals("randomHex(16) produced $hex", 32, hex.length)
            assertTrue(hex.all { it in hexDigits })
        }
    }

    @Test
    fun `32 bytes of hex are 64 lowercase hex characters`() {
        repeat(4) {
            val hex = randomHex(32)
            assertEquals("randomHex(32) produced $hex", 64, hex.length)
            assertTrue(hex.all { it in hexDigits })
        }
    }

    @Test
    fun `no draw drops a byte's leading zero`() {
        // The padding is the part an unpadded format loses, and a 16-byte token
        // holds a byte below 0x10 most of the time, so a run of draws catches it.
        repeat(16) {
            assertEquals(32, randomHex(16).length)
        }
    }
}