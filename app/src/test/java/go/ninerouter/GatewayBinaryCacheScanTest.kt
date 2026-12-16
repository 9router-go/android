package go.ninerouter.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The gateway library the APK bundles is fetched on every CI run - a ~20 MB
 * release asset plus its SHA256SUMS.txt, over a download a re-run of the same
 * commit performs again unchanged. The asset is content-addressed by tag
 * (scripts/fetch-gateway.sh verifies the digest published beside it), so it
 * caches exactly the way the Robolectric jar above it already does.
 *
 * What this scan pins is the part that makes such a cache worth having: the
 * restore must sit *before* the step that fetches, the key must move when
 * either the fetch script or the pinned gateway version moves, the entry must
 * name the gateway library alone (a restored stale libcloudflared.so would
 * survive a run that never rebuilds it), and the fetch step must read the
 * restored file rather than download over it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GatewayBinaryCacheScanTest {

    @Test
    fun `ci caches the gateway library before the version is resolved`() {
        val steps = steps(workflow("ci.yml"))
        val cached = steps.filter { it.paths.contains(LIB) }

        assertEquals(
            "exactly one step may cache $LIB; found ${cached.map { it.name }}",
            1,
            cached.size,
        )
        val cache = cached.single()

        // The library alone, not its directory: the directory also holds
        // libcloudflared.so, which every run rebuilds from source, and a
        // restored copy of it would outlive the build that should have
        // replaced it.
        assertEquals(
            "the cache entry must name the gateway library alone",
            listOf(LIB),
            cache.paths,
        )

        // A key that moves with the fetch script: the script is what verifies
        // the bytes, so an entry written by an older script is not known to be
        // the same binary. It moves with the pin for the other reason - a
        // bumped gatewayVersion is a different asset under the same name.
        val key = cache.key
        assertTrue(
            "the $LIB cache key must be hashed on the fetch script: $key",
            key.contains("hashFiles('scripts/fetch-gateway.sh')"),
        )
        assertTrue(
            "the $LIB cache key must move when the pinned gateway version does: $key",
            key.contains("hashFiles('gradle.properties')"),
        )

        // Only the pull_request path may write this key: it is the one path
        // whose version is known before the download - the pin in
        // gradle.properties. A push resolves the newest upstream tag, so an
        // entry it wrote under a pin-derived key would be another version's
        // asset, and the next pull_request build would ship it.
        assertEquals(
            "the $LIB cache step must be scoped to the pull_request event",
            "github.event_name == 'pull_request'",
            cache.condition,
        )

        val fetch = steps.single { it.name == "Resolve the gateway version" }
        assertTrue(
            "the $LIB cache step must restore before the gateway is fetched",
            steps.indexOf(cache) < steps.indexOf(fetch),
        )
    }

    @Test
    fun `release caches the gateway library keyed by the resolved tag`() {
        val steps = steps(workflow("release.yml"))
        val cached = steps.filter { it.paths.contains(LIB) }

        assertEquals(
            "exactly one step may cache $LIB; found ${cached.map { it.name }}",
            1,
            cached.size,
        )
        val cache = cached.single()
        assertEquals(
            "the cache entry must name the gateway library alone",
            listOf(LIB),
            cache.paths,
        )

        // Here the tag is known before any download - it arrives in the matrix
        // from the resolve job - so the key names it directly rather than
        // hashing a file that only the pull_request path reads.
        val key = cache.key
        assertTrue(
            "the $LIB cache key must name the resolved tag: $key",
            key.contains("matrix.tag"),
        )
        assertTrue(
            "the $LIB cache key must be hashed on the fetch script: $key",
            key.contains("hashFiles('scripts/fetch-gateway.sh')"),
        )

        val fetch = steps.single { it.name == "Fetch the gateway" }
        assertTrue(
            "the $LIB cache step must restore before the gateway is fetched",
            steps.indexOf(cache) < steps.indexOf(fetch),
        )
    }

    @Test
    fun `a restored gateway library is read instead of downloaded over`() {
        for (workflow in listOf("ci.yml", "release.yml")) {
            val steps = steps(workflowFile(workflow))
            val fetch =
                steps.singleOrNull { it.name == "Resolve the gateway version" || it.name == "Fetch the gateway" }
                    ?: error("$workflow has no step that fetches the gateway")
            assertTrue(
                "$workflow's ${fetch.name} must read the restored $LIB",
                fetch.run.contains(LIB),
            )
            assertTrue(
                "$workflow's ${fetch.name} must test the restored $LIB before fetching",
                fetch.run.contains("[ -f"),
            )
            assertTrue(
                "$workflow's ${fetch.name} must still fetch when nothing was restored",
                fetch.run.contains("scripts/fetch-gateway.sh"),
            )
        }
    }

    /** One workflow step: its name, its `if:` guard, cache paths, cache key and `run:` body. */
    private data class Step(
        val name: String,
        val condition: String,
        val paths: List<String>,
        val key: String,
        val run: String,
    )

    private fun steps(file: File): List<Step> {
        val lines = file.readLines().filterNot { it.trimStart().startsWith("#") }
        val blocks = mutableListOf<List<String>>()
        var current: MutableList<String>? = null
        for (line in lines) {
            if (Regex("^ {6}- ").containsMatchIn(line)) {
                // The `- ` belongs to the list, not to the step: dropping it
                // leaves the step's own keys at the indent their siblings use.
                current = mutableListOf(line.removePrefix("      - "))
                blocks += current
            } else {
                current?.add(line)
            }
        }
        return blocks.map { block ->
            val body = block.joinToString("\n")
            Step(
                name = Regex("""(?m)^\s*name:\s*(.*?)\s*$""").find(body)?.groupValues?.get(1) ?: "",
                condition = Regex("""(?m)^\s*if:\s*(.*?)\s*$""").find(body)?.groupValues?.get(1) ?: "",
                paths = Regex("""(?m)^\s*path:\s*(.*?)\s*$""").findAll(body)
                    .map { it.groupValues[1] }
                    .toList(),
                key = Regex("""(?m)^\s*key:\s*(.*?)\s*$""").find(body)?.groupValues?.get(1) ?: "",
                run = runBlock(block),
            )
        }
    }

    /** The `run: |` body of one step, with comments dropped and indentation flattened. */
    private fun runBlock(block: List<String>): String {
        val start = block.indexOfFirst { Regex("""^\s+run:\s*\|?\s*$""").containsMatchIn(it) }
        if (start < 0) return ""
        val indent = block[start].takeWhile { it == ' ' }.length
        val collected = mutableListOf<String>()
        for (line in block.drop(start + 1)) {
            val blank = line.isBlank()
            val deeper = line.takeWhile { it == ' ' }.length > indent
            if (!blank && !deeper) break
            collected += line.removePrefix(" ".repeat(indent + 2))
        }
        return collected.joinToString("\n")
    }

    private fun workflow(name: String): File = workflowFile(name)

    private fun workflowFile(name: String): File = File(repoRoot(), ".github/workflows/$name")

    /** The repository root, found by walking up to the workflows directory. */
    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, ".github/workflows").isDirectory) {
            dir = dir.parentFile
        }
        return dir ?: error("cannot find .github/workflows from ${File("").absolutePath}")
    }

    private companion object {
        const val LIB = "app/src/main/jniLibs/arm64-v8a/lib9router.so"
    }
}