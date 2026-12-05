package go.ninerouter.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The guard the issue asks for: `DashboardApi` grew to ~60 methods with no
 * call site, and each one is a parser nobody can notice is wrong. This test
 * reflects over the class's public suspend methods and fails on any of them
 * that no file under `src` calls — the same shape as `scripts/check-strings.sh`
 * for the string corpus: the gate stays green with no test edit, and a future
 * method added without a screen, service or test caller turns CI red here
 * rather than drifting unnoticed until a gateway contract changes under it.
 *
 * The scan is a call-shape grep (`name(`) over every Kotlin source in the
 * module's own tree, the client file excluded — a name that only appears in a
 * comment or a KDoc link is not a call.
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

    /** Every Kotlin source in this module except the client file itself. */
    private fun callerSources(): List<String> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/java/go/ninerouter/DashboardApi.kt").isFile) {
            dir = dir.parentFile
        }
        val module = dir ?: error(
            "cannot find the module source tree from " + File("").absolutePath,
        )
        return module.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.name != "DashboardApi.kt" }
            .map { it.readText() }
            .toList()
    }
}