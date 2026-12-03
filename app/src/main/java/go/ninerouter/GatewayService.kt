package go.ninerouter.app

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder

import androidx.core.app.ServiceCompat
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

/**
 * Owns the gateway child process.
 *
 * The gateway is a stock arm64 build of the same Go binary that runs on the
 * server, launched as a child of this service with stdin closed. That last
 * detail matters: the binary checks whether stdin is a terminal and shows an
 * interactive menu when it is, and a child whose stdin is a pipe reads EOF on
 * that menu and boots the server instead. Closing stdin is what makes the
 * Android launch behave like the service-unit launch.
 *
 * One gateway runs on this device — the operator's own. Its files live in the
 * data directory [GatewayLaunch] resolves, and a change to the port, the bind
 * address or that directory takes effect on the next [restart].
 *
 * Lifecycle: the process is started once and left running. It is stopped only
 * by [ACTION_STOP] or by onDestroy, both of which ask the gateway to shut down
 * first so it can drain its SQLite writes and in-flight SSE streams, and only
 * then force-kill what is left.
 */
class GatewayService : Service() {
    companion object {
        private const val TAG = "GatewayService"
        const val ACTION_STOP = "go.ninerouter.app.action.STOP"
        const val ACTION_START = "go.ninerouter.app.action.START"
        const val ACTION_RESTART = "go.ninerouter.app.action.RESTART"

        /**
         * Starts the gateway.
         *
         * The service is a foreground service, so it has to be started through
         * `startForegroundService` to get the five-second window it posts its
         * notification in.
         */
        fun start(context: Context) {
            val intent = Intent(context, GatewayService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        /** Stops the gateway. A no-op when the service is already gone. */
        fun stop(context: Context) {
            val intent = Intent(context, GatewayService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: IllegalStateException) {
                // The service is already gone; nothing to stop.
            }
        }

        /**
         * Replaces the child for a configuration change.
         *
         * A restart is the only way to apply a changed port, host or data
         * directory: those values are read when the child's environment is
         * built, so an edit to them does nothing until the process is replaced.
         */
        fun restart(context: Context) {
            val intent = Intent(context, GatewayService::class.java).apply {
                action = ACTION_RESTART
            }
            context.startService(intent)
        }

        /** True when the gateway has a live child process. */
        fun isRunning(): Boolean = InstanceRegistry.isRunning

        /** The gateway's launch time, or 0 when it is not running. */
        fun startedAt(): Long = InstanceRegistry.startedAt
    }

    /** Guards [restarting]; see [restartAsync]. */
    private val restartLock = Any()

    /** True while a restart is running, so a second request is dropped. */
    @Volatile
    private var restarting = false

    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun service(): GatewayService = this@GatewayService
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        GatewayNotification.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The notification has to be posted within five seconds of
        // startForegroundService, or the system kills the process. It is posted
        // before the child is launched so a slow extraction cannot cost the
        // app its life.
        val notification = GatewayNotification.build(
            this,
            getString(R.string.gateway_starting),
            GatewayNotification.contentIntent(this),
            GatewayNotification.stopIntent(this),
        )
        ServiceCompat.startForeground(
            this,
            GatewayNotification.NOTIFICATION_ID,
            notification,
            GatewayNotification.foregroundType(),
        )

        when (intent?.action) {
            ACTION_STOP -> {
                stopGateway()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                // Off the main thread. stopGateway waits up to 8s for the
                // shutdown acknowledgement and then up to 10s for the exit,
                // and onStartCommand runs on the main thread: a Set that
                // changed the port blocked the UI for the whole budget, which
                // on device is long enough for Android to show "9router-go
                // isn't responding". The notification says the work is
                // happening, so nothing is lost by not blocking.
                restartAsync()
                return START_STICKY
            }
            else -> startGateway()
        }
        return START_STICKY
    }

    /**
     * Stops the current child and starts a new one with the configuration as it
     * stands now.
     *
     * The stop is the graceful one — the shutdown endpoint, then `destroy()` as
     * the fallback — so a restart does not cut a SQLite write that a plain stop
     * would have drained. The new child is started on the same call stack, which
     * is why this is safe to call from the UI thread: the wait is bounded by
     * [stopGateway]'s own deadline.
     */
    private fun restartGateway() {
        // stopService = false. stopGateway ends with stopSelf(), which tells the
        // system this service has nothing left to do - and on a restart there
        // is: the new child is started on the very next line. Measured on
        // device, calling it here left the gateway dead after a Set: the log
        // showed "Server stopped gracefully" and no new start, while the
        // preference the operator had just written was never applied.
        stopGateway(stopService = false)
        startGateway()
    }

    /**
     * Runs [restartGateway] on a worker thread, one restart at a time.
     *
     * Two restarts are issued by one Set on purpose: the bind change restarts
     * the gateway, and the tunnel re-enable in the new process needs the
     * listener to exist. Letting them overlap is what produced a service with
     * no live child earlier, so a second request that arrives while one is in
     * flight is dropped - the restart already reads the configuration as it
     * stands, so a queued duplicate would only restart the same values again.
     */
    private fun restartAsync() {
        synchronized(restartLock) {
            if (restarting) {
                AppLog.w("GatewayService", "restart already in progress; request dropped")
                return
            }
            restarting = true
        }
        updateNotification(getString(R.string.gateway_restarting))
        Thread {
            try {
                restartGateway()
            } catch (e: Exception) {
                AppLog.e("GatewayService", "restart failed", e)
                fail(getString(R.string.gateway_failed), e)
            } finally {
                synchronized(restartLock) { restarting = false }
            }
        }.apply {
            name = "gateway-restart"
            isDaemon = true
            start()
        }
    }

    /**
     * Starts the gateway, if it is not already running.
     *
     * The working directory, `DATA_DIR`, `HOST` and `PORT` come from
     * [GatewayLaunch], so the child's files and its listener are the ones the
     * Settings screen shows.
     */
    private fun startGateway() {
        if (InstanceRegistry.isRunning) {
            updateNotification(getString(R.string.gateway_running))
            return
        }

        // Before the environment is built: the tunnel's DNS hook is this
        // forwarder's port, and a port of 0 means cloudflared falls back to
        // `[::1]:53` and every lookup fails.
        DnsProxies.ensureRunning(this)
        val dataDir = GatewayLaunch.dataDir(this)
        val log = GatewayLaunch.logFile(this)
        val binary = GatewayBinary.resolve(this)
        if (!dataDir.isDirectory) dataDir.mkdirs()

        // The CLI token is derived from two files the gateway itself writes, and
        // the only writer today is daemon.Stop — a path this app does not use.
        // Without them, the stop would derive an empty token and every stop
        // would fall back to destroy(). Creating them on every launch means the
        // stop path is authenticated from the very first start.
        ensureTokenFiles(dataDir)

        val builder = ProcessBuilder(
            binary.absolutePath,
            // No arguments: the bare invocation with a non-terminal stdin is
            // the supported headless path.
        ).directory(dataDir)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))

        builder.environment().apply {
            putAll(GatewayLaunch.env(this@GatewayService))
            // LOG_FILE is redundant with redirectOutput here, but the gateway
            // reads it for the paths it opens itself.
            put("LOG_FILE", log.absolutePath)
        }

        try {
            val env = builder.environment()
            val started = startProcess(binary, builder)
            InstanceRegistry.put(
                started,
                env["HOST"] ?: GatewayConfig(this).host,
                env["PORT"]?.toIntOrNull() ?: GatewayConfig(this).portOrDefault(),
            )
            // A child whose stdin were the inherited pipe would read EOF on the
            // menu; closing it is what makes the bare invocation boot the
            // server. See the class doc.
            started.outputStream.close()

            Thread {
                try {
                    val code = started.waitFor()
                    // Only the current child may report its exit. A restart
                    // leaves this thread parked on the replaced process; when
                    // it finally wakes it must not clear or stop a child that
                    // is now the live one.
                    if (!InstanceRegistry.removeIfCurrent(started)) {
                        AppLog.w("GatewayService", "replaced gateway exited with code $code")
                    } else {
                        updateNotification(getString(R.string.gateway_stopped))
                        AppLog.w("GatewayService", "gateway exited with code $code")
                        stopSelf()
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }.apply {
                name = "gateway-waiter"
                isDaemon = true
                start()
            }

            updateNotification(getString(R.string.gateway_running))
        } catch (e: IOException) {
            fail(getString(R.string.gateway_failed), e)
        }
    }

    /**
     * Starts the gateway, falling back to the bundled binary when the writable
     * one cannot be executed.
     *
     * The fallback exists because the failure is not detectable before the
     * attempt: whether `exec()` of a file under `filesDir` is permitted is a
     * property of the SELinux domain the whole app runs in, not of the file's
     * mode, so `canExecute()` returns true on a binary that then fails with
     * `EACCES` ("error=13"). Targeting API 28 keeps the permissive domain (see
     * `build.gradle`), but a device that refuses anyway would otherwise leave an
     * in-place gateway update as a permanently broken install: the updated copy
     * is what [GatewayBinary.resolve] prefers, and nothing else would ever start.
     *
     * The stale copy is deleted rather than left in place, so the next resolve
     * does not return it again, and so an operator who reads the log sees one
     * warning instead of one per start.
     */
    private fun startProcess(binary: File, builder: ProcessBuilder): Process {
        try {
            return builder.start()
        } catch (e: IOException) {
            val bundled = runCatching { GatewayBinary.bundled(this) }.getOrNull() ?: throw e
            when (execFallback(attempted = binary, bundled = bundled)) {
                Fallback.RETHROW -> throw e
                Fallback.RETRY_WITH_BUNDLED -> {
                    AppLog.w(
                        "GatewayService",
                        "updated gateway cannot be executed (${e.message}); falling back to the bundled one",
                    )
                    binary.delete()
                    // The recorded version described the file just deleted, so the
                    // update check must compare against the bundled version again.
                    // This is what makes the stale-copy path self-healing: without the
                    // sidecar's removal the next check would read the failed binary's
                    // version and report "up to date" over a gateway that is not
                    // running that version at all.
                    GatewayBinaryStage.clear(this)
                    builder.command()[0] = bundled.absolutePath
                    return builder.start()
                }
            }
        }
    }

    /**
     * Stops the gateway.
     *
     * The shutdown request runs off the main thread: a service's onDestroy and
     * its action handler both run there, where Android throws
     * NetworkOnMainThreadException instead of letting an HTTP call through.
     * Caught and logged as a failed stop, that exception made every stop fall
     * back to destroy() and cut a SQLite write mid-transaction.
     */
    private fun stopGateway(stopService: Boolean = true) {
        val current = InstanceRegistry.process
        if (current == null) {
            if (stopService) stopSelf()
            return
        }
        // The connectors live in the gateway process, so they are torn down
        // here, while the gateway can still answer — after the shutdown they
        // only report Unreachable and the gateway-side state stays stale.
        teardownTunnels()
        // Read the recorded address BEFORE the claim is released: releasing
        // clears it, and the stop has to address the child that is actually
        // running rather than the configuration as it stands now.
        val launched = InstanceRegistry.address()

        // Release the claim before the shutdown, not after. The waiter thread
        // for this child is parked in waitFor() and wakes the moment the
        // gateway exits - which is before startGateway registers the
        // replacement. A claim released afterwards let that waiter win the
        // race and stopSelf(), so the restart ended with no service to run the
        // new child.
        InstanceRegistry.removeIfCurrent(current)

        // A wildcard bind is not a dialable address: the child listens on every
        // interface and loopback is the one this process can reach. Measured on
        // device, dialling `0.0.0.0:<port>` failed with "Failed to connect" for
        // a gateway that was answering on 127.0.0.1, which turned every stop
        // into destroy() and cut the SQLite drain the request exists for.
        val host = launched?.first ?: GatewayConfig(this).host
        val port = launched?.second ?: GatewayConfig(this).portOrDefault()
        val stopHost = if (host == "0.0.0.0" || host == "::" || host.isEmpty()) {
            GatewayConfig.DEFAULT_HOST
        } else {
            host
        }

        val acknowledged = try {
            CompletableFuture
                .supplyAsync {
                    GatewayStop.request(GatewayLaunch.dataDir(this), stopHost, port)
                }
                .get(8, TimeUnit.SECONDS)
        } catch (e: Exception) {
            AppLog.w("GatewayService", "stop request did not complete", e)
            false
        }

        try {
            if (!current.waitFor(10, TimeUnit.SECONDS)) {
                current.destroy()
                current.waitFor(2, TimeUnit.SECONDS)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            current.destroy()
        }

        if (!acknowledged) {
            AppLog.w("GatewayService", "gateway did not acknowledge the stop; process destroyed")
        }

        if (stopService) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * Ends the Cloudflare and Tailscale connectors, best effort.
     *
     * Both live in the gateway process, which the stop or restart above is
     * about to take down, and neither survives it: cloudflared's child is gone
     * with the gateway, and an embedded Tailscale node does not answer a
     * status probe on a port nobody is listening on. So a stop that only
     * drained the gateway left a public address pointing at a dead port and a
     * node that still thought it was up.
     *
     * Off the caller's thread: these are network calls, and stopGateway can be
     * reached from onDestroy, which runs on the main thread. Each call is
     * guarded on its own so one refusal does not skip the other, and the
     * outcome is logged rather than surfaced — the gateway going down is the
     * user-visible effect, and a failed tunnel teardown is retried by the next
     * start.
     */
    private fun teardownTunnels() {
        CompletableFuture
            .supplyAsync {
                val api = TunnelApiClient(this@GatewayService)
                runBlocking {
                    runCatching { api.disable() }
                        .onFailure { AppLog.w(TAG, "tunnel teardown failed", it) }
                        .onSuccess { r ->
                            if (r is TunnelApiClient.Result.Unreachable) {
                                AppLog.w(TAG, "cloudflare teardown not acknowledged")
                            } else {
                                AppLog.i(TAG, "cloudflare tunnel stopped with gateway")
                            }
                        }
                    runCatching { api.tailscaleDisable() }
                        .onFailure { AppLog.w(TAG, "tailscale teardown failed", it) }
                        .onSuccess { r ->
                            if (r is TunnelApiClient.Result.Unreachable) {
                                AppLog.w(TAG, "tailscale teardown not acknowledged")
                            } else {
                                AppLog.i(TAG, "tailscale stopped with gateway")
                            }
                        }
                }
            }
            .get(20, TimeUnit.SECONDS)
    }

    /**
     * Creates the two hex files the gateway derives its CLI token from, if they
     * are absent.
     *
     * The gateway reads them but writes them only on a path this app does not
     * use (`daemon.Stop`), so an Android launch would leave them missing and
     * [GatewayStop] would derive an empty token — turning every stop into an
     * unauthenticated request that the server answers with 401.
     *
     * The bytes are 16 and 32 hex characters respectively, matching what the Go
     * side generates with `readOrCreateHexFile`; the derivation only ever
     * concatenates them, so any hex of the right shape works. SecureRandom is
     * the same source the Go side uses.
     */
    private fun ensureTokenFiles(dataDir: File) {
        try {
            val machineId = File(dataDir, "machine-id")
            if (!machineId.isFile) {
                machineId.writeText(randomHex(16))
            }
            val authDir = File(dataDir, "auth").apply { mkdirs() }
            val secret = File(authDir, "cli-secret")
            if (!secret.isFile) {
                secret.writeText(randomHex(32))
            }
        } catch (e: Exception) {
            // Not fatal: the gateway still runs, and a stop that cannot
            // authenticate falls back to destroying the process.
            AppLog.w("GatewayService", "could not create token files", e)
        }
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        java.security.SecureRandom().nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    /** Replaces the single foreground notification's text. */
    private fun updateNotification(text: String) {
        val notification = GatewayNotification.build(
            this,
            text,
            GatewayNotification.contentIntent(this),
            GatewayNotification.stopIntent(this),
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(GatewayNotification.NOTIFICATION_ID, notification)
    }

    private fun fail(message: String, cause: Exception) {
        InstanceRegistry.remove()
        AppLog.e("GatewayService", message, cause)
        updateNotification(message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // A foreground service dying while its gateway keeps running leaves a
        // process nothing can reach, which is a leak that outlives the app.
        //
        // Off the main thread: stopGateway waits for the child to drain, and
        // Android kills an ANR-ing service on top of whatever the drain was
        // protecting. The thread is not joined - onDestroy cannot wait - but
        // the process stays alive while it runs because the system does not
        // reap a process that still has a live thread.
        if (InstanceRegistry.isRunning) {
            Thread({ stopGateway() }, "gateway-destroy-stop").start()
        }
        // Nothing left to forward for: the only consumer is the cloudflared
        // this service spawns, and the next start rebinds the same port.
        DnsProxies.stopAll()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The user swiped the app away. The gateway keeps running: that is the
        // point of a foreground service, and a proxy that dies with the task
        // list is not useful.
        super.onTaskRemoved(rootIntent)
    }
}

/**
 * What to do when `ProcessBuilder.start()` fails on the binary it was handed.
 *
 * Extracted from [GatewayService.startProcess] as a pure decision so the device
 * behaviour it encodes - the one thing on the whole start path that cannot be
 * exercised on a JVM, because `exec()` permission is a property of the SELinux
 * domain rather than of the file - can still be asserted. The effects around it
 * (logging, deleting the stale copy, clearing the version sidecar, rewriting
 * the command and retrying) are owned by the caller and stay on the device;
 * this answers only "should we retry with the bundled binary, or give up".
 */
internal enum class Fallback {
    /** Retry `start()` with the bundled binary as the command. */
    RETRY_WITH_BUNDLED,

    /** The failure is not recoverable by swapping the binary; rethrow it. */
    RETHROW,
}

/**
 * Decides whether a failed `exec()` of [attempted] should be retried with
 * [bundled].
 *
 * The one case that must rethrow rather than retry: [attempted] *is* the
 * bundled binary. Retrying would run the same bytes that just failed, and a
 * second identical `start()` call would fail again - which reads as a hang on a
 * device rather than the honest "this binary cannot run" it already knew.
 *
 * Everything else retries. The staged copy failing is not a fact about the
 * gateway binary; it is a fact about this device's policy, and the bundled
 * copy comes from the installer's `nativeLibraryDir`, which every device grants.
 */
internal fun execFallback(attempted: File, bundled: File): Fallback =
    if (attempted.absolutePath == bundled.absolutePath) {
        Fallback.RETHROW
    } else {
        Fallback.RETRY_WITH_BUNDLED
    }
