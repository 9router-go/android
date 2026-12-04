package go.ninerouter.app

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The failure path around an install session's write.
 *
 * `PackageInstaller` keeps an APK's bytes for as long as the session is open,
 * and only a commit or an abandon ends one — so a write that throws leaves the
 * session holding an APK nobody will ever install, and every later update
 * attempt fails with a broken session until the process dies. None of that is
 * reachable on a device without a release to download, which is why the
 * decision sits behind [SessionSink]: [commitOrAbandon] is the branch a JVM can
 * produce, and the failure that breaks updates forever is the one that must be
 * tested.
 */
class InstallSessionTest {

    /**
     * A session that records what it was asked to do and fails on demand.
     *
     * The failure is thrown from the same place the device would throw it —
     * inside `openWrite` or `commit` — so the test exercises the paths the
     * exception is actually raised on.
     */
    private class FakeSink : SessionSink {
        var writes = 0
        var commits = 0
        var abandons = 0
        var writeFailure: Throwable? = null
        var commitFailure: Throwable? = null
        var abandonFailure: Throwable? = null

        override fun write(apk: File) {
            writes++
            writeFailure?.let { throw it }
        }

        override fun commit() {
            commits++
            commitFailure?.let { throw it }
        }

        override fun abandon() {
            abandons++
            abandonFailure?.let { throw it }
        }
    }

    private val apk = File("9router-go.apk")

    @Test
    fun `a failed write abandons the session and rethrows the original error`() {
        val sink = FakeSink().apply {
            writeFailure = IOException("write failed: no space")
        }

        val thrown = assertThrows("the write's error reaches the caller", IOException::class.java) {
            commitOrAbandon(sink, apk)
        }

        assertEquals("write failed: no space", thrown.message)
        assertEquals(1, sink.abandons)
    }

    @Test
    fun `a failed write does not commit`() {
        // Half an install is not something to finish: committing after a failed
        // write would install an APK whose bytes ended somewhere unknown.
        val sink = FakeSink().apply {
            writeFailure = IOException("write failed")
        }

        assertThrows(IOException::class.java) { commitOrAbandon(sink, apk) }

        assertEquals(0, sink.commits)
        assertEquals(1, sink.abandons)
    }

    @Test
    fun `a failed commit abandons the session too`() {
        // The session is already half-written at that point, and PackageInstaller
        // does not clean it up for us.
        val sink = FakeSink().apply {
            commitFailure = IOException("commit failed")
        }

        val thrown = assertThrows("the commit's error reaches the caller", IOException::class.java) {
            commitOrAbandon(sink, apk)
        }

        assertEquals("commit failed", thrown.message)
        assertEquals(1, sink.abandons)
    }

    @Test
    fun `an abandon failure is suppressed, not returned instead of the write error`() {
        val sink = FakeSink().apply {
            writeFailure = IOException("write failed: no space")
            abandonFailure = IOException("abandon failed")
        }

        val thrown = assertThrows(IOException::class.java) { commitOrAbandon(sink, apk) }

        assertEquals("write failed: no space", thrown.message)
        // The abandon's failure is recorded, not dropped and not promoted.
        val suppressed = thrown.suppressed
        assertEquals(1, suppressed.size)
        assertEquals("abandon failed", (suppressed.single() as IOException).message)
    }

    @Test
    fun `the happy path commits once and never abandons`() {
        val sink = FakeSink()

        commitOrAbandon(sink, apk)

        assertEquals(1, sink.writes)
        assertEquals(1, sink.commits)
        assertEquals(0, sink.abandons)
    }
}