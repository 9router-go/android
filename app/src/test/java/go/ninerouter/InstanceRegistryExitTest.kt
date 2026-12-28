package go.ninerouter.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * What [InstanceRegistry] remembers about how its child died.
 *
 * The waiter thread already sees the exit code and used to drop it after one
 * log line, so nothing on the device could answer "why did the gateway stop"
 * after the notification had been replaced. The registry now keeps the last
 * exit — code and time — current-guarded like [InstanceRegistry.removeIfCurrent],
 * the way every process supervisor keeps the child's last exit status.
 *
 * A restart leaves the previous child's waiter parked in `waitFor()`; when it
 * wakes, the replaced child's code must not overwrite the record, which is
 * what the second test pins.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InstanceRegistryExitTest {

    /** A child that never runs: the registry only ever asks it to be alive. */
    private class FakeProcess : Process() {
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun isAlive(): Boolean = true
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
    }

    @Before
    fun clearTheClaim() {
        InstanceRegistry.remove()
    }

    @After
    fun clearTheClaimAgain() {
        InstanceRegistry.remove()
    }

    @Test
    fun `putExit records the current child's exit code`() {
        val child = FakeProcess()
        InstanceRegistry.put(child, "127.0.0.1", 20557)

        assertTrue("putExit on the recorded child must report it recorded", InstanceRegistry.putExit(child, 137))

        val exit = InstanceRegistry.lastExit()
        assertNotNull("the registry holds no exit record after putExit", exit)
        assertEquals("the recorded code must be the one put", 137, exit!!.code)
        assertTrue("the recorded time must be a real elapsedRealtime reading", exit.at >= 0L)
    }

    @Test
    fun `putExit for a replaced child is ignored`() {
        val old = FakeProcess()
        InstanceRegistry.put(old, "127.0.0.1", 20557)
        assertTrue(InstanceRegistry.putExit(old, 5))

        // A restart replaces the child while the old one's waiter is still
        // parked; when that waiter wakes, its code must not overwrite the
        // record of the child that is now the live one.
        val fresh = FakeProcess()
        InstanceRegistry.put(fresh, "127.0.0.1", 20558)

        assertFalse("a replaced child's exit must not be recorded", InstanceRegistry.putExit(old, 137))
        assertEquals("the record must still be the current child's exit", 5, InstanceRegistry.lastExit()?.code)
    }
}