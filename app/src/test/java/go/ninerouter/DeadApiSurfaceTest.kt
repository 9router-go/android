package go.ninerouter.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The guard the issue asks for: `DashboardApi` grew to ~60 methods with no
 * call site, and each one is a parser nobody can notice is wrong. Two gates
 * live here, both source-shaped rather than behaviour-shaped so the module
 * compiles and runs them with no fixture:
 *
 * 1. every public suspend method of `DashboardApi` has a call site — a future
 *    method added without a screen, service or test caller turns CI red here
 *    rather than drifting unnoticed until a gateway contract changes under it.
 * 2. every `data class` it declares that carries a `from`/`listFrom` parser
 *    has a non-test caller. Gate 1 alone cannot see a whole parser class go
 *    orphaned: `usageProviders()` and `providerLiveUsage(id)` were deleted
 *    and `ProviderRef` / `ConnectionLiveUsage` survived with their parsers
 *    and only test callers — the routes died, the parsers did not.
 *
 * Both scans are call-shape greps (`name(`) over every Kotlin source in the
 * module's own tree, the client file excluded from gate 1 — a name that only
 * appears in a comment or a KDoc link is not a call.
 */
class DeadApiSurfaceTest {

    @Test
    fun `every public suspend method has a call site`() {
        val methods = DashboardApi::class.java.declaredMethods
            .filter { java.lang.reflect.Modifier.isPublic(it.modifiers) && !it.isSynthetic }
            .filter { it.parameterTypes.any { p -> p.name == "kotlin.coroutines.Continuation" } }
            .map { it.name }
            .distinct()
            .sorted()

        val callers = callerSources()
        val dead = methods.filter { name ->
            val call = Regex("\\b" + Regex.escape(name) + "\\s*\\(")
            callers.none { call.containsMatchIn(it) }
        }

        assertTrue(
            "DashboardApi public suspend methods with no call site in app/src: " +
                dead.joinToString(", "),
            dead.isEmpty(),
        )
    }

    /**
     * A parser class is dead when nothing outside its own declaration reaches
     * it. The caller set is every main-source Kotlin file (test files excluded:
     * a test written against a parser is not a caller of it), and the class's
     * own `data class` block is cut out of the client file first — a
     * declaration, its companion and its KDoc never call themselves. What
     * stays keeps sibling parsers alive: `QuotaRow.listFrom` is reached from
     * `ConnectionLiveUsage.from`, `UsageTotals.from` from `UsageByKey.from`.
     */
    @Test
    fun `every parsed wire data class has a non-test caller`() {
        val source = File(moduleDir(), "src/main/java/go/ninerouter/DashboardApi.kt").readText()

        val dead = Regex("""(?m)^data class (\w+)\(""")
            .findAll(source)
            .map { it.groupValues[1] }
            .filter { hasParser(source, it) }
            .filter { name ->
                nonTestSources(name).none {
                    Regex("\\b" + Regex.escape(name) + "\\b").containsMatchIn(it)
                }
            }
            .toList()

        assertTrue(
            "DashboardApi data classes with a from/listFrom parser and no " +
                "non-test caller in app/src: " + dead.joinToString(", "),
            dead.isEmpty(),
        )
    }

    /**
     * The per-gateway `changePassword(baseUrl, current, newPassword)` overload
     * had no call site outside its own tests: the 2-arg form resolves the
     * primary's own URL, and no second-instance rotation ever reached it. It
     * is deleted; this gate keeps the unreachable shape from drifting back —
     * a public suspend declaration taking a `baseUrl` parameter is a rotation
     * aimed at a gateway nothing in the app selects.
     */
    @Test
    fun `no public suspend method takes a baseUrl parameter`() {
        val source = File(
            moduleDir(),
            "src/main/java/go/ninerouter/DashboardAuthClient.kt",
        ).readText()

        val dead = Regex("""(?m)^\s*suspend fun (\w+)\(([^)]*)\)""")
            .findAll(source)
            .filter { it.groupValues[2].contains("baseUrl") }
            .map { it.groupValues[1] }
            .toList()

        assertTrue(
            "DashboardAuthClient public suspend methods taking a baseUrl " +
                "parameter (the unreachable per-gateway overload): " +
                dead.joinToString(", "),
            dead.isEmpty(),
        )
    }

    /** Every Kotlin source in this module except the client file itself. */
    private fun callerSources(): List<String> =
        moduleDir().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.name != "DashboardApi.kt" }
            .map { it.readText() }
            .toList()

    /** The module directory, found by walking up to the client file. */
    private fun moduleDir(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/java/go/ninerouter/DashboardApi.kt").isFile) {
            dir = dir.parentFile
        }
        return dir
            ?: error("cannot find the module source tree from " + File("").absolutePath)
    }

    /** Whether the class's declaration block declares `from` or `listFrom`. */
    private fun hasParser(source: String, name: String): Boolean =
        Regex("""\bfun (from|listFrom)\s*\(""").containsMatchIn(declaredBlock(source, name))

    /** The class's `data class X( ... { ... }` block, braces matched. */
    private fun declaredBlock(source: String, name: String): String {
        val start = source.indexOf("data class $name(")
        if (start < 0) return ""
        val open = source.indexOf('{', start)
        if (open < 0) return ""
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(start, i + 1)
                }
            }
            i++
        }
        return ""
    }

    /** Main sources, with this class's own declaration block cut out. */
    private fun nonTestSources(name: String): List<String> =
        moduleDir().walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.path.contains("/src/main/") }
            .map { file ->
                val text = file.readText()
                if (file.name != "DashboardApi.kt") {
                    text
                } else {
                    text.replace(declaredBlock(text, name), " ")
                }
            }
            .toList()
}