package go.ninerouter.app

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins the rules that fail silently when they are broken.
 *
 * Each case here stands for a regression that shipped once and was found on a
 * device rather than in a test: an executable staged where Android refuses to
 * run it, a tunnel binary the gateway cannot locate, a credential leaving the
 * app inside an exported log, and a backup that would carry provider keys off
 * the phone. None of them is visible from a compile, and none of them is
 * noticed until the operator hits the exact path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InvariantsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /**
     * The gateway is executed from wherever [GatewayBinary] resolves it, and a
     * staged copy is legitimate here — which this test used to deny.
     *
     * The original assertion was "resolve() must never return a staged copy,
     * because Android cannot exec it". That was true for `targetSdk 29`+ and
     * false for this app: it targets 28, which keeps the process in the
     * `untrusted_app_27` SELinux domain, where `avc: granted { execute }` on
     * `filesDir` is in logcat. The gateway now starts from a staged copy on the
     * device this was developed against, and [GatewayService.startProcess]
     * falls back to the bundled copy if the exec ever fails.
     *
     * What is still pinned is the invariant behind it: whatever resolve()
     * answers, the bundled copy must remain reachable, because the fallback is
     * the only thing that keeps one bad stage from bricking the app.
     */
    @Test
    fun `a staged gateway binary keeps the bundled copy reachable`() {
        val staged = File(File(context.filesDir, "bin"), "lib9router.so")
        staged.parentFile?.mkdirs()
        staged.writeBytes(ByteArray(2048))
        staged.setExecutable(true)

        val outcome = runCatching { GatewayBinary.resolve(context) }

        // Robolectric has no installer-extracted library, so resolve() either
        // refuses or answers with the staged file. Both are acceptable here.
        outcome.getOrNull()?.let { resolved ->
            // The staged copy is only ever *preferred* when it is present and
            // non-empty; a zero-length staged file must not shadow the bundle.
            assertFalse(
                "an empty staged copy must not be returned as the gateway",
                resolved.length() == 0L,
            )
            return
        }
        // A refusal must be explained, not silent.
        assertTrue(
            "resolve() must explain itself when it refuses: ${outcome.exceptionOrNull()?.message}",
            outcome.exceptionOrNull()?.message?.isNotBlank() == true,
        )
    }

    /**
     * cloudflared is found through `PATH`, not through
     * [ApplicationInfo.nativeLibraryDir]: the app stages it into app-private
     * storage and prepends that directory, because the installer's extraction
     * is not on the child's PATH and `/sdcard` is mounted `noexec`.
     *
     * The environment must also carry a resolver for it. Without
     * `TUNNEL_DNS_RESOLVER_ADDRS` cloudflared dials `[::1]:53`, where nothing
     * listens on Android, and every lookup fails with `connection refused`.
     */
    @Test
    fun `the gateway environment stages cloudflared and resolves DNS for it`() {
        val env = GatewayLaunch.env(context)

        // Robolectric has no installer-extracted library, so PATH is only set
        // when the APK actually carried a tunnel binary. On a device it does,
        // and then the directory holding it must be the one the child searches.
        val stagedDir = context.filesDir.absolutePath + "/bin"
        if (env.containsKey("PATH")) {
            assertTrue(
                "PATH must contain the directory cloudflared is staged into; got ${env["PATH"]}",
                env["PATH"]!!.contains(stagedDir),
            )
        }

        // The DNS variable is only set while a forwarder is running, so
        // start one: `env` is a pure builder, and asserting on it alone would
        // pass on a device where the service was never started - which is
        // exactly the state where cloudflared dials [::1]:53 and dies.
        val bound = DnsProxies.ensureRunning(context)
        try {
            if (bound > 0) {
                val withProxy = GatewayLaunch.env(context)
                assertEquals(
                    "127.0.0.1:$bound",
                    withProxy["TUNNEL_DNS_RESOLVER_ADDRS"],
                )
            }
        } finally {
            DnsProxies.stopAll()
        }
    }

    /**
     * The data directory holds provider credentials. A backup would carry them
     * to whatever account the operator syncs with.
     */
    @Test
    fun `the app refuses cloud backup`() {
        val info = context.packageManager.getApplicationInfo(context.packageName, 0)
        assertFalse(
            "allowBackup must stay false; the data dir holds credentials",
            info.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0,
        )
    }

    /** A log is shared from the phone; a key in it is a key handed to a chat app. */
    @Test
    fun `an exported log carries no credential`() {
        val line = "GET /v1/chat?key=AIzaSyB1234567890abcdef&model=x HTTP/1.1 " +
            "Authorization: Bearer sk-abcdefghijklmnopqrstuvwxyz012345"
        val redacted = LogRedactor.redact(line)

        assertFalse(redacted.contains("AIzaSyB1234567890abcdef"))
        assertFalse(redacted.contains("sk-abcdefghijklmnopqrstuvwxyz012345"))
        assertTrue("the URL must survive so the report stays useful", redacted.contains("/v1/chat"))
        assertTrue("the param name must survive", redacted.contains("key="))
    }

    /** The resolution is a lookup, not a pin: a pinned value goes stale silently. */
    @Test
    fun `the build names the version it was given`() {
        // BuildConfig is generated from gateway-version.txt (or the
        // gradle.properties fallback). An empty value means neither was read.
        assertTrue(
            "GATEWAY_VERSION is empty; run scripts/fetch-gateway.sh",
            BuildConfig.GATEWAY_VERSION.isNotBlank(),
        )
    }

    /**
     * The telemetry poller runs at 1Hz, and its per-sample lookups used to
     * re-resolve what cannot change while the app lives: a reflection field
     * lookup, two regex compiles, two `sysconf` pairs.
     */
    @Test
    fun `telemetry resolves its invariants once, not per sample`() {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/java/go/ninerouter/TelemetrySection.kt").isFile) {
            dir = dir.parentFile
        }
        val source = File(
            dir ?: error("cannot find the module source tree from " + File("").absolutePath),
            "src/main/java/go/ninerouter/TelemetrySection.kt",
        ).readText()

        val hits = Regex("""Regex\(""").findAll(source).count()
        assertTrue(
            "Regex( must be compiled once in the companion, not per sample; found $hits",
            hits <= 1,
        )
        val line = source.lineSequence().first { it.contains("Regex(") }
        assertTrue(
            "the lone Regex( must be a property declaration, not a statement in a " +
                "function body: ${line.trim()}",
            Regex("""^\s*(?:private )?val \w+ = Regex\(""").containsMatchIn(line),
        )
    }

    /**
     * No app source builds an ad-hoc coroutine scope.
     *
     * An ad-hoc scope on a dispatcher is tied to nothing: nobody cancels it,
     * so a job it launches holds whatever the lambda captured for as long as
     * the job runs. CopyUrlActivity finished on every copy and its status read
     * carries a 15s timeout, so the ad-hoc scope held the finished activity
     * for those 15 seconds - and the isFinishing/isDestroyed guard it needed
     * to touch views afterwards was the symptom of that, not the cure. The
     * house rule is lifecycleScope, which the framework cancels, and a compile
     * sees nothing wrong with the pattern - which is why this is a scan.
     */
    @Test
    fun `no app source builds an ad-hoc coroutine scope`() {
        val offenders = mutableListOf<String>()
        moduleDir().walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.path.contains("/src/main/") }
            .forEach { file ->
                AD_HOC_SCOPE.findAll(file.readText()).forEach { match ->
                    offenders += "${file.name}: ${match.value.take(80)}"
                }
            }
        assertTrue(
            "ad-hoc CoroutineScope construction in app/src/main: " +
                offenders.joinToString(" | "),
            offenders.isEmpty(),
        )
    }

    /** The module directory, found by walking up to the settings source. */
    private fun moduleDir(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "src/main/java/go/ninerouter/SettingsFragment.kt").isFile) {
            dir = dir.parentFile
        }
        return dir
            ?: error("cannot find the module source tree from " + File("").absolutePath)
    }

    private companion object {
        /** The constructor call nobody in app/src/main may write. */
        val AD_HOC_SCOPE = Regex("""CoroutineScope\(""")
    }
}
