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
         * How long [stopGateway] waits for the child to exit once the shutdown
         * was requested.
         *
         * The gateway's graceful stop is a 0.5s pre-delay plus a 20s budget
         * (`server.Shutdown` 5s + pool close + usage flush 3s), so the wait
         * has to outlast that budget: a wait under it reaches destroy() -
         * SIGKILL - while the child is still draining, which is the cut SQLite
         * write the shutdown request exists to prevent. The old 10s made the
         * app's own teardown fire at ~11s on any drain slower than ~9s.
         */
        private const val CHILD_EXIT_BUDGET_SECONDS = 25L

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
            } catch (e: IllegalStateException) {
                // Not only "the service is already gone": the API-26 background
                // start restriction refuses a startService from the background the
                // same way, and a stop dropped with no log line leaves the
                // gateway running under a UI that reports it stopped.
                AppLog.w(TAG, "stop not delivered", e)
            }
        }

        /**
         * Replaces the child for a configuration change.
         *
         * A restart is the only way to apply a changed port, host or data
         * directory: those values are read when the child's environment is
         * built, so an edit to them does nothing until the process is replaced.
         *
         * The guard and the fallback match [stop] and [start]: if the child
         * exited between the caller's check and this call the service is gone,
         * and a backgrounded app may not start it with `startService` — the
         * restart path posts a notification anyway, so it goes out through
         * `startForegroundService` instead.
         */
        fun restart(context: Context) {
            val intent = Intent(context, GatewayService::class.java).apply {
                action = ACTION_RESTART
            }
            try {
                context.startService(intent)
            } catch (_: IllegalStateException) {
                context.startForegroundService(intent)
            }
        }

        /** True when the gateway has a live child process. */
        fun isRunning(): Boolean = InstanceRegistry.isRunning

        /** The gateway's launch time, or 0 when it is not running. */
        fun startedAt(): Long = InstanceRegistry.startedAt
    }

    /** Guards [commandState]; see [submitCommand]. */
    private val commandLock = Any()

    /**
     * State of the single command path: the stop, restart or destroy command
     * running now and the one queued behind it. Guarded by [commandLock].
     */
    private var commandState = CommandState()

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
                submitCommand(ServiceCommand.STOP)
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                submitCommand(ServiceCommand.RESTART)
                return START_STICKY
            }
            // A start is a command like any other: it used to run straight
            // from this branch on the main thread, with no planCommand
            // decision, so it could land while a stop or a restart was in
            // flight - beside a stop's own teardown it left a child running
            // with the service already destroyed, and beside a restart it
            // bound the port the restart's replacement was about to bind.
            else -> {
                submitCommand(ServiceCommand.START)
                return START_STICKY
            }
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
     * Puts [command] on the service's one command path and returns.
     *
     * Stop, restart and destroy each ran wherever they landed before this: a
     * restart on a worker thread of its own, a stop on the main thread from
     * [onStartCommand], onDestroy on a thread it spawned. Nothing ordered
     * them, so a stop that arrived while a restart was in flight addressed the
     * child the restart had already torn down - and its `stopSelf()` then took
     * the service down before, or just after, the restart's replacement
     * existed. The operator asked for a restart and the gateway stopped itself
     * one command later.
     *
     * [planCommand] decides what the incoming command does against whatever is
     * running, and only a command that runs now reaches [runCommand]. A
     * command that must apply to the state the running one produces is queued
     * by that decision itself and is picked up when the running command
     * finishes, so it acts on the new child rather than on the state the
     * running command replaced.
     *
     * Neither caller can wait: [onStartCommand] runs on the main thread, where
     * a stop's drain is long enough for Android to show "9router-go isn't
     * responding", and onDestroy cannot block. Both return at once; the
     * command thread keeps the process alive while it drains, because the
     * system does not reap a process that still has a live thread.
     */
    private fun submitCommand(command: ServiceCommand) {
        val decision = synchronized(commandLock) {
            planCommand(commandState, command).also { commandState = it.state }
        }
        when (decision.plan) {
            CommandPlan.RUN -> runCommand(command)
            CommandPlan.QUEUED -> AppLog.w(
                TAG,
                "$command queued; it applies to the state the running command produces",
            )
            CommandPlan.DROPPED -> AppLog.w(TAG, "$command dropped; a command is in flight")
        }
    }

    /**
     * Runs [command] on a worker thread, then whatever it handed over to.
     *
     * Off the main thread for the reason [submitCommand] gives: the stop
     * waits up to 8s for the shutdown acknowledgement and then up to 10s for
     * the exit. The handover is read inside the lock, so a command submitted
     * while this one ran either finds the queue slot taken or finds the path
     * idle - both are [planCommand]'s decision, not this one's.
     */
    private fun runCommand(command: ServiceCommand) {
        Thread(
            {
                var current = command
                while (true) {
                    try {
                        executeCommand(current)
                    } catch (e: Exception) {
                        AppLog.e(TAG, "$current failed", e)
                        fail(getString(R.string.gateway_failed), e)
                    }
                    val next = synchronized(commandLock) {
                        val queued = commandState.queued
                        commandState = commandFinished(commandState)
                        queued
                    }
                    if (next == null) break
                    current = next
                }
            },
            "gateway-command",
        ).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Performs [command]'s device effects. Everything here needs the device -
     * a child process, the notification manager, `stopSelf()` - and the
     * decision of when it may run was already made by [planCommand].
     */
    private fun executeCommand(command: ServiceCommand) {
        when (command) {
            ServiceCommand.START -> startGateway()
            ServiceCommand.RESTART -> {
                // The restart is a transition of its own: the child is about to
                // be replaced, and a surface following the broadcast should see
                // "restarting" rather than infer it from a stop it knows is not
                // final. The stop and the new registration announce themselves
                // from their own points.
                GatewayStateBroadcast.announce(GatewayStateBroadcast.GatewayState.RESTARTING)
                updateNotification(getString(R.string.gateway_restarting))
                restartGateway()
            }
            // A destroy is a stop the service asked for: the child teardown and
            // the stopSelf are the same effects, and the precedence that makes
            // it a separate command was decided in planCommand.
            ServiceCommand.STOP, ServiceCommand.DESTROY -> stopGateway(stopService = true)
        }
    }

    /** True while a stop, restart or destroy command is in flight. */
    private fun commandInFlight(): Boolean =
        synchronized(commandLock) { commandState.running != null }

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

        // The whole start body is inside the try, not just the exec: the binary
        // is resolved first, and GatewayBinary.bundled throws
        // IllegalStateException when the native library is missing from
        // `nativeLibraryDir` or not executable — both a malformed APK. That
        // defect used to escape onStartCommand after the foreground
        // notification was already posted, so the service died mid-start and
        // the operator saw a notification that explained nothing. fail() is
        // the service's own vocabulary for a failed start: it logs, clears the
        // registry, repaints the notification with the reason and stops the
        // service on its own terms.
        try {
            // Before the environment is built: the tunnel's DNS hook is this
            // forwarder's port, and a port of 0 means cloudflared falls back to
            // `[::1]:53` and every lookup fails.
            DnsProxies.ensureRunning(this)
            val dataDir = GatewayLaunch.dataDir(this)
            val log = GatewayLaunch.logFile(this)
            val binary = GatewayBinary.resolve(this)
            if (!dataDir.isDirectory) dataDir.mkdirs()

            // The CLI token is derived from two files the gateway itself writes,
            // and the only writer today is daemon.Stop — a path this app does
            // not use. Without them, the stop would derive an empty token and
            // every stop would fall back to destroy(). Creating them on every
            // launch means the stop path is authenticated from the very first
            // start.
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

            val env = builder.environment()
            val started = startProcess(binary, builder)
            InstanceRegistry.put(
                started,
                env["HOST"] ?: GatewayConfig(this).host,
                env["PORT"]?.toIntOrNull() ?: GatewayConfig(this).portOrDefault(),
            )
            // The registration IS the transition: a tile or widget following
            // [GatewayStateBroadcast] learns the gateway is up at the instant
            // it is, not a poll interval later.
            GatewayStateBroadcast.announce(GatewayStateBroadcast.GatewayState.RUNNING)
            // A child whose stdin were the inherited pipe would read EOF on the
            // menu; closing it is what makes the bare invocation boot the
            // server. See the class doc.
            started.outputStream.close()

            Thread {
                try {
                    val code = started.waitFor()
                    // Record the exit while the claim still stands: this thread
                    // is the only place the code exists, and the notification
                    // below reads it back out of the registry.
                    InstanceRegistry.putExit(started, code)
                    // Only the current child may report its exit. A restart
                    // leaves this thread parked on the replaced process; when
                    // it finally wakes it must not clear or stop a child that
                    // is now the live one.
                    if (!InstanceRegistry.removeIfCurrent(started)) {
                        AppLog.w("GatewayService", "replaced gateway exited with code $code")
                        // The replacement owns the registry now: this child's
                        // exit is not the gateway stopping, so nothing is
                        // announced — a surface following the broadcast must
                        // not hear "stopped" about a gateway that is up.
                    } else {
                        // The child's own exit is a transition like any other:
                        // the registry just went from running to not, and a
                        // surface following [GatewayStateBroadcast] hears it
                        // here rather than discovering it a poll later.
                        GatewayStateBroadcast.announce(GatewayStateBroadcast.GatewayState.STOPPED)
                        val stopped = InstanceRegistry.lastExit()
                        updateNotification(
                            if (stopped != null) {
                                getString(R.string.gateway_stopped_with_code, stopped.code)
                            } else {
                                getString(R.string.gateway_stopped)
                            },
                        )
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
        } catch (e: Exception) {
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
     * warning instead of one per start. That delete is why the decision below
     * is made on the failure's *cause*: only an `EACCES` says this device's
     * policy refuses the file, and only then is the copy known to be unusable.
     */
    private fun startProcess(binary: File, builder: ProcessBuilder): Process {
        try {
            return builder.start()
        } catch (e: IOException) {
            val bundled = runCatching { GatewayBinary.bundled(this) }.getOrNull() ?: throw e
            when (execFallback(attempted = binary, bundled = bundled, cause = e)) {
                Fallback.RETHROW -> throw e
                Fallback.RETRY_WITH_BUNDLED -> {
                    AppLog.w(
                        "GatewayService",
                        "updated gateway cannot be executed (${e.message}); falling back to the bundled one",
                    )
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
        //
        // The release is also the announcement: from here on the registry says
        // "not running", and a surface following [GatewayStateBroadcast] must
        // hear it at the same moment, not a poll interval later.
        if (InstanceRegistry.removeIfCurrent(current)) {
            GatewayStateBroadcast.announce(GatewayStateBroadcast.GatewayState.STOPPED)
        }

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
                // Strictly more than the request's own connect + read budget,
                // so the socket's read timeout is what ends a request to a
                // gateway that is not draining. A wait equal to that sum
                // expired at the same instant the read was going to, and every
                // stop took the TimeoutException branch - the one that
                // destroy()s a gateway mid-drain.
                .get(GatewayStop.STOP_BUDGET_MS, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            AppLog.w("GatewayService", "stop request did not complete", e)
            false
        }

        try {
            if (!current.waitFor(CHILD_EXIT_BUDGET_SECONDS, TimeUnit.SECONDS)) {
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
                            if (r is TunnelApiClient.Result.Unreachable ||
                                r is TunnelApiClient.Result.Unreadable
                            ) {
                                AppLog.w(TAG, "cloudflare teardown not acknowledged")
                            } else {
                                AppLog.i(TAG, "cloudflare tunnel stopped with gateway")
                            }
                        }
                    runCatching { api.tailscaleDisable() }
                        .onFailure { AppLog.w(TAG, "tailscale teardown failed", it) }
                        .onSuccess { r ->
                            if (r is TunnelApiClient.Result.Unreachable ||
                                r is TunnelApiClient.Result.Unreadable
                            ) {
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
     *
     * Each write goes through a temp file and a rename, and a file that exists
     * is regenerated when it no longer holds its hex: `writeText` truncates
     * first, so a process death between the truncate and the write leaves a
     * zero-length file that the `!isFile` guard never replaces, and
     * [GatewayStop] derives an empty token from it — every stop from then on
     * short-circuits before its request and the service falls back to
     * `destroy()`, the SIGKILL cut of a SQLite write.
     */
    private fun ensureTokenFiles(dataDir: File) {
        try {
            val machineId = File(dataDir, "machine-id")
            if (!machineId.isHexFile(32)) {
                writeHexFile(machineId, 32)
            }
            val authDir = File(dataDir, "auth").apply { mkdirs() }
            val secret = File(authDir, "cli-secret")
            if (!secret.isHexFile(64)) {
                writeHexFile(secret, 64)
            }
        } catch (e: Exception) {
            // Not fatal: the gateway still runs, and a stop that cannot
            // authenticate falls back to destroying the process.
            AppLog.w("GatewayService", "could not create token files", e)
        }
    }

    /** True when [file] holds exactly [length] lowercase hex characters. */
    private fun File.isHexFile(length: Int): Boolean =
        isFile && readText().trim().let { it.length == length && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

    /**
     * Writes [hexChars] hex characters to [file] with no partial state a reader
     * can see, and reads back to prove the write landed.
     *
     * The temp file and the rename are what keep a truncated write invisible;
     * the read-back is what catches a full /data partition lying about a
     * rename. On failure both files are deleted so the next start regenerates
     * instead of trusting a half-written secret.
     */
    private fun writeHexFile(file: File, hexChars: Int) {
        val hex = randomHex(hexChars / 2)
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            temp.writeText(hex)
            // Remove the target first: renameTo does not replace an existing
            // file on every filesystem this runs on.
            if (file.exists()) file.delete()
            if (!temp.renameTo(file)) error("rename failed")
            if (file.readText() != hex) error("read-back mismatch")
        } finally {
            temp.delete()
        }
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
        // The destroy goes through the same command path as the stop and the
        // restart, so one that arrives while a restart is in flight is applied
        // to the child that restart starts rather than tearing it down
        // mid-flight - and is queued by planCommand when that is the right
        // answer. submitCommand returns at once, so onDestroy still cannot
        // wait for the drain; the command thread keeps the process alive while
        // it runs because the system does not reap a process that still has a
        // live thread.
        if (InstanceRegistry.isRunning || commandInFlight()) {
            submitCommand(ServiceCommand.DESTROY)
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
 * A command on [GatewayService]'s single command path.
 *
 * STOP and DESTROY have the same effects - tear the child down, then stop the
 * service - and are separate commands only because their precedence differs: a
 * destroy is the service itself going away, so it wins against a restart that
 * is mid-flight, where a stop does not.
 *
 * START is on the same path for the reason the others are: a start that ran
 * wherever it landed could land *during* an in-flight stop or restart. Behind
 * a restart it is queued, so it applies to the child the restart produces
 * rather than racing it; against a stop or a destroy it is dropped, because
 * the child it would otherwise build is exactly the one that command is
 * removing.
 */
internal enum class ServiceCommand {
    /** Starts the gateway, if it is not already running: the `else` branch of `onStartCommand`. */
    START,

    /** Replaces the child with a fresh one: `ACTION_RESTART`. */
    RESTART,

    /** Tears the child down and stops the service: `ACTION_STOP`. */
    STOP,

    /** The service is being destroyed while a command is in flight. */
    DESTROY,
}

/**
 * What an incoming command does against the command path's current state.
 */
internal enum class CommandPlan {
    /** Nothing is running: execute this command now. */
    RUN,

    /**
     * A command is running and this one must be applied to the state that
     * command produces, not the state it replaced: run it next.
     */
    QUEUED,

    /**
     * The outcome is already owned by the running or queued command: drop
     * this one.
     */
    DROPPED,
}

/**
 * The state of the command path: the command executing now and the one waiting
 * for it. At most one command runs at a time and at most one waits.
 */
internal data class CommandState(
    val running: ServiceCommand? = null,
    val queued: ServiceCommand? = null,
)

/** The plan for an incoming command and the state the path moves to. */
internal data class CommandDecision(
    val plan: CommandPlan,
    val state: CommandState,
)

/**
 * Decides what [incoming] does against [state].
 *
 * This is the sequencing the service used to leave to chance, with each
 * command running wherever it landed. The rules the device behaviour needs,
 * in the order they are checked:
 *
 * - A **stop during a restart** is queued, not dropped: it must apply to the
 *   child the restart starts, not the one it replaced, and it takes the queue
 *   slot from a start that would only re-arm that child.
 * - A **restart during a stop** is dropped: the stop is draining the child the
 *   operator asked to remove, and a restart would resurrect exactly that. A
 *   restart behind a running restart is dropped for the reason the old restart
 *   path dropped it - one Set issues two restarts on purpose, and the one in
 *   flight already reads the configuration as it stands.
 * - A **start during a restart** is queued: it applies to the child the
 *   restart produces, not the one it replaced, so two children never race for
 *   the same port. A **start during a stop** is dropped for the reason a
 *   restart is - the stop is removing the very child the start would build -
 *   and a **start against an already-queued command** is dropped, because it
 *   never replaces what is waiting.
 * - A **destroy** beats everything: it is queued behind a restart, and it
 *   replaces a queued stop, because the service is going away and nothing the
 *   restart produces survives it.
 */
internal fun planCommand(state: CommandState, incoming: ServiceCommand): CommandDecision {
    val queued = state.queued
    if (queued != null) {
        // Something is already waiting for the running command, and it already
        // answers a stop or a restart. Only a destroy, or a stop behind a
        // queued start, takes its place - the start would just re-arm the
        // child the stop removes.
        val next = if (incoming == ServiceCommand.DESTROY && queued != ServiceCommand.DESTROY) {
            ServiceCommand.DESTROY
        } else if (incoming == ServiceCommand.STOP && queued == ServiceCommand.START) {
            ServiceCommand.STOP
        } else {
            queued
        }
        val plan = if (next === queued) CommandPlan.DROPPED else CommandPlan.QUEUED
        return CommandDecision(plan, state.copy(queued = next))
    }
    val running = state.running
        ?: return CommandDecision(CommandPlan.RUN, CommandState(incoming))
    return when {
        incoming == ServiceCommand.DESTROY -> CommandDecision(
            CommandPlan.QUEUED,
            state.copy(queued = ServiceCommand.DESTROY),
        )

        running == ServiceCommand.RESTART && incoming == ServiceCommand.STOP ->
            CommandDecision(CommandPlan.QUEUED, state.copy(queued = ServiceCommand.STOP))

        running == ServiceCommand.RESTART && incoming == ServiceCommand.START ->
            CommandDecision(CommandPlan.QUEUED, state.copy(queued = ServiceCommand.START))

        else -> CommandDecision(CommandPlan.DROPPED, state)
    }
}

/**
 * The state after [CommandState.running] finishes: the queued command, if there
 * is one, takes its place. The idle state when nothing is queued.
 */
internal fun commandFinished(state: CommandState): CommandState =
    state.queued?.let { CommandState(it) } ?: CommandState()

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
 * [cause] is what separates the two remaining outcomes, and it is the whole
 * difference between a policy block and a broken download. Only the `EACCES`
 * shapes ("error=13", "EACCES", "Permission denied") are the documented case:
 * a binary under `filesDir` the app's SELinux domain may not `exec()`. Any
 * other `IOException` - ETXTBSY ("error=26") on a binary still being written,
 * ENOMEM, EIO, ENOENT on a download that never finished - is not a fact about
 * the device's policy, and retrying on it deletes a download that was fine and
 * permanently downgrades the install. Those rethrow.
 *
 * Omit [cause] only from a caller that genuinely has none; it defaults to the
 * retry, which is what the decision did before the cause was threaded.
 */
internal fun execFallback(
    attempted: File,
    bundled: File,
    cause: IOException? = null,
): Fallback =
    if (attempted.absolutePath == bundled.absolutePath) {
        Fallback.RETHROW
    } else if (cause != null && !cause.isExecRefused()) {
        Fallback.RETHROW
    } else {
        Fallback.RETRY_WITH_BUNDLED
    }

/**
 * True when [this] is the `EACCES` shape `ProcessBuilder.start()` reports for a
 * binary the app's SELinux domain may not `exec()`.
 *
 * The errno is the only part of the message that carries the reason, and it is
 * spelled three different ways across the messages Android emits
 * ("error=13", "EACCES", "Permission denied"), so all three are matched rather
 * than the one the local device happens to print. A message-less `IOException`
 * says nothing about a policy refusal, so it is not one of them - and it
 * rethrows, because the alternative deletes the binary.
 */
private fun IOException.isExecRefused(): Boolean {
    val text = message?.lowercase() ?: return false
    return "error=13" in text || "eacces" in text || "permission denied" in text
}

/** The one generator every hex token on this path draws from. */
private val SECURE_RANDOM = java.security.SecureRandom()

/**
 * [bytes] cryptographically random bytes, as lowercase hex.
 *
 * One shared [SECURE_RANDOM] rather than a fresh instance per call: a
 * `SecureRandom` constructed each time re-seeds its DRBG, and
 * [GatewayService.ensureTokenFiles] runs on the main thread inside the 5 s
 * `startForegroundService` window, so the seeding cost lands on every launch.
 *
 * Plain digit arithmetic rather than `"%02x".format(it)`: the format string is
 * parsed once per byte, which on the 48 bytes a launch writes is 48 formatter
 * constructions for something `toString(16)` already answers.
 */
internal fun randomHex(bytes: Int): String {
    val buf = ByteArray(bytes)
    SECURE_RANDOM.nextBytes(buf)
    return buf.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
