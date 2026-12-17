package go.ninerouter.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
/**
 * Pins where the gateway's data directory resolves to before the operator has
 * picked one.
 *
 * The rule is that "no saved entry" is not "no directory": the gateway starts
 * against `filesDir/data` on a fresh install and writes its credential files
 * there, so any caller that resolves to null reads an empty token and reports
 * "unauthorized" against a gateway that is running fine. [DataDirStore] owns
 * that answer now, and these tests keep every caller honest about it.
 *
 * The stored-entry cases run under Robolectric: [DataDirEntry.resolveDir]
 * reads the context's external files dir and the store's SharedPreferences,
 * neither of which exists on the bare JVM.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DataDirResolveTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun `the fallback is the app-private data folder`() {
        val dir = DataDirStore.fallbackDir(temp.root)
        assertEquals(File(temp.root, "data"), dir)
    }

    @Test
    fun `the fallback directory is created`() {
        val dir = DataDirStore.fallbackDir(temp.root)
        assertTrue("expected $dir to exist", dir.isDirectory)
    }

    @Test
    fun `the fallback is stable across calls`() {
        // The gateway start path and the CLI token read must agree; if the
        // fallback were not deterministic the two could resolve to different
        // folders and the token would never match.
        assertEquals(
            DataDirStore.fallbackDir(temp.root),
            DataDirStore.fallbackDir(temp.root),
        )
    }

    @Test
    fun `a path entry and a content entry decoding to the same name resolve apart`() {
        // A path entry picked at <external files>/Documents and a tree grant
        // whose document id decodes to "Documents" name the same directory
        // under the data root. Two rows that resolve to one database make the
        // switch between them a no-op the migrator refuses.
        val external = context.getExternalFilesDir(null)!!
        val store = DataDirStore(context)
        val pathEntry = store.add("Documents", File(external, "Documents").absolutePath, false)
        val contentEntry = store.add("Documents", "primary:Documents", true)

        val fromPath = pathEntry.resolveDir(context)
        val fromContent = contentEntry.resolveDir(context)

        assertNotNull(fromPath)
        assertNotNull(fromContent)
        assertNotEquals(
            "a path entry and a content entry must not resolve to one directory, both were $fromPath",
            fromPath!!.absolutePath,
            fromContent!!.absolutePath,
        )
    }
}
