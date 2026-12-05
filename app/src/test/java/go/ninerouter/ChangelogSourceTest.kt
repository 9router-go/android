package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.runBlocking

/**
 * The Change Log source decision, which the fallback to a GitHub raw URL
 * made untestable: gateway first, locally cached copy second, and nothing
 * third — AGENTS.md §4.6 forbids the third party.
 *
 * [changelogFrom] is the seam the modal-driven code path runs through with
 * `fetch` bound to `ApiClient.getText` ([DashboardApi.changelog]); here the
 * recorded fetch stands in for the network, so "no request ever goes to a
 * non-gateway host" is an assertion rather than a promise in a comment.
 */
class ChangelogSourceTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var cacheFile: File

    @Before
    fun cacheFile() {
        cacheFile = File(folder.newFolder(), CHANGELOG_FILE)
    }

    private fun cache() = ChangelogCache(cacheFile)

    // ── chooseChangelog: the pure decision ─────────────────────────────

    @Test
    fun `the gateway answer wins over a cached copy`() {
        assertEquals("v2 — live", chooseChangelog("v2 — live", "v1 — cached"))
    }

    @Test
    fun `a blank gateway answer is silence, not an answer`() {
        // The gateway answers 200 with an empty body when it has no changelog;
        // treating that as an answer is what used to reach GitHub.
        assertEquals("v1 — cached", chooseChangelog("", "v1 — cached"))
        assertEquals("v1 — cached", chooseChangelog("   \n", "v1 — cached"))
    }

    @Test
    fun `a cached copy is used when the gateway is silent`() {
        assertEquals("v1 — cached", chooseChangelog(null, "v1 — cached"))
        assertEquals("", chooseChangelog(null, "").orEmpty())
    }

    @Test
    fun `nothing third when neither source has a copy`() {
        assertNull(chooseChangelog(null, null))
        assertNull(chooseChangelog(null, ""))
    }

    // ── changelogFrom: the fetch, the cache, the order ─────────────────

    @Test
    fun `a gateway answer is returned and cached for next time`() = runBlocking {
        val md = changelogFrom(fetch = { "v2 — live" }, cache = cache())

        assertEquals("v2 — live", md)
        assertEquals("v2 — live", cache().read())
    }

    @Test
    fun `a silent gateway falls to the cached copy`() = runBlocking {
        val cache = cache()
        cache.save("v1 — cached")

        assertEquals("v1 — cached", changelogFrom(fetch = { null }, cache = cache))
    }

    @Test
    fun `a silent gateway with no cache is nothing, not a third party`() = runBlocking {
        assertNull(changelogFrom(fetch = { null }, cache = cache()))
    }

    @Test
    fun `no request ever goes to a non-gateway host`() = runBlocking {
        val asked = mutableListOf<String>()
        // The silent gateway is the defect case: the fallback this replaces
        // answered it by dialling raw.githubusercontent.com.
        changelogFrom(fetch = { path -> asked += path; null }, cache = cache())

        assertEquals(listOf(CHANGELOG_PATH), asked)
        assertTrue("each request is a gateway-relative path", asked.all { it.startsWith("/") })
    }
}