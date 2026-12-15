package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Pins the version record's semantics, which is the only part of the staged
 * binary a reader can observe without running it.
 *
 * The reason a sidecar exists at all: the version that decides whether a
 * binary-only release is an update has to be a value this app can read *before*
 * starting the process it is deciding whether to replace, and a Go binary
 * carries no such value that is cheap to extract.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayBinaryStageTest {

    private fun context() = RuntimeEnvironment.getApplication()

    private fun stage() = GatewayBinaryStage

    @Test
    fun `no staged copy reports no version`() {
        assertNull(stage().stagedVersion(context()))
        assertNull(GatewayBinary.staged(context()))
    }

    @Test
    fun `staging records the version the binary came from`() {
        val downloaded = File.createTempFile("gateway", ".bin").apply {
            writeBytes(ByteArray(16) { 7 })
        }
        val file = stage().stage(context(), downloaded, "v1.9.18-exp.7")

        assertEquals(File(GatewayBinary.stagedDir(context()), "lib9router.so"), file)
        assertEquals("v1.9.18-exp.7", stage().stagedVersion(context()))
        assertTrue(GatewayBinary.staged(context()) != null)
        assertTrue("staged binary must be executable", file.canExecute())
    }

    @Test
    fun `a zero-length staged file is not a usable binary`() {
        // A download interrupted before its first byte would otherwise look like
        // a valid staged copy to a resolve() that only tested for existence.
        GatewayBinary.stagedDir(context()).mkdirs()
        File(GatewayBinary.stagedDir(context()), "lib9router.so").writeBytes(ByteArray(0))

        assertNull(GatewayBinary.staged(context()))
    }

    @Test
    fun `clearing removes both the binary and its version`() {
        val downloaded = File.createTempFile("gateway", ".bin").apply { writeBytes(ByteArray(8)) }
        stage().stage(context(), downloaded, "v1.9.18-exp.7")

        stage().clear(context())

        assertNull(GatewayBinary.staged(context()))
        assertNull(stage().stagedVersion(context()))
    }

    @Test
    fun `clearing removes a zero-length staged binary and its sidecar`() {
        // A download interrupted before its first byte: `staged()` answers null
        // for it, so a clear that deletes through `staged()` leaves the broken
        // copy at the path `resolve()` prefers, and the next start runs the
        // same broken bytes again.
        val dir = GatewayBinary.stagedDir(context())
        dir.mkdirs()
        File(dir, "lib9router.so").writeBytes(ByteArray(0))
        File(dir, "version.txt").writeText("v1.9.18-exp.7")

        stage().clear(context())

        assertFalse("the staged binary itself must be gone", File(dir, "lib9router.so").exists())
        assertFalse("the version sidecar must be gone", File(dir, "version.txt").exists())
    }

    @Test
    fun `a blank version sidecar reads as no version`() {
        // An unreadable-or-empty sidecar would otherwise be compared against as
        // though it named the running binary.
        GatewayBinary.stagedDir(context()).mkdirs()
        File(GatewayBinary.stagedDir(context()), "version.txt").writeText("\n   \n")

        assertNull(stage().stagedVersion(context()))
    }

    @Test
    fun `staging twice keeps the second version, not the first`() {
        val download = File.createTempFile("gateway", ".bin").apply { writeBytes(ByteArray(8)) }
        stage().stage(context(), download, "v1.9.18-exp.7")
        stage().stage(context(), download, "v1.9.19")

        assertEquals("v1.9.19", stage().stagedVersion(context()))
        // Exactly one binary: the replace must not leave the old one behind
        // under a second name.
        assertEquals(1, GatewayBinary.stagedDir(context()).listFiles { f -> f.name.endsWith(".so") }?.size)
    }

    @Test
    fun `staging leaves no temp files behind`() {
        val download = File.createTempFile("gateway", ".bin").apply { writeBytes(ByteArray(8)) }
        stage().stage(context(), download, "v1.9.18-exp.7")

        assertFalse(
            "a leftover .tmp would be staged as the next binary",
            GatewayBinary.stagedDir(context()).listFiles()!!.any { it.name.endsWith(".tmp") },
        )
    }

    @Test
    fun `staged file is executable, complete and leaves no temp`() {
        // Pins the documented safety property: the replace leaves an
        // executable copy with exactly the downloaded bytes, and nothing
        // non-executable behind at the preferred path.
        val bytes = ByteArray(16) { 7 }
        val download = File.createTempFile("gateway", ".bin").apply { writeBytes(bytes) }
        val file = stage().stage(context(), download, "v1.9.18-exp.7")

        assertArrayEquals(bytes, file.readBytes())
        assertTrue("staged binary must be executable", file.canExecute())
        assertFalse(
            "no temp file may remain at the preferred path",
            GatewayBinary.stagedDir(context()).listFiles()!!.any { it.name.endsWith(".tmp") },
        )
    }

    /**
     * The replace a second staging performs over the binary the next start
     * will run.
     *
     * The order inside `atomicCopy` is the whole point: the temp copy is made
     * executable *before* the rename, so the only moment the preferred path
     * holds a file is the moment it holds a complete, executable one — and the
     * second staging is the normal case, an update applied over a previous
     * update. A chmod dropped by a refactor leaves the replaced binary inert
     * at the path `resolve()` prefers, which reads as a gateway that cannot
     * start after an update.
     */
    @Test
    fun `staging over a live target replaces it with the new executable bytes`() {
        stage().stage(
            context(),
            File.createTempFile("gateway", ".bin").apply { writeBytes(ByteArray(16) { 1 }) },
            "v1.9.18-exp.7",
        )
        val target = File(GatewayBinary.stagedDir(context()), "lib9router.so")
        assertTrue("the first staged binary is executable", target.canExecute())

        val second = ByteArray(16) { 2 }
        val replaced = stage().stage(
            context(),
            File.createTempFile("gateway", ".bin").apply { writeBytes(second) },
            "v1.9.19",
        )

        assertEquals(target, replaced)
        assertArrayEquals(
            "the target must hold the new bytes, not the ones it replaced",
            second,
            target.readBytes(),
        )
        assertTrue(
            "the replaced binary must still be executable at the preferred path",
            target.canExecute(),
        )
        assertEquals("v1.9.19", stage().stagedVersion(context()))
        assertFalse(
            "no temp file may survive the replace",
            GatewayBinary.stagedDir(context()).listFiles()!!.any { it.name.endsWith(".tmp") },
        )
    }
}