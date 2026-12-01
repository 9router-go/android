package go.ninerouter.app

/**
 * The one gateway process this app runs.
 *
 * This used to be a map keyed by instance id, because the app could run several
 * gateways at once for sale. Personal use runs one, so the state is one process
 * and one start time — and the service still reads it through this object, so
 * the launch, stop and status paths cannot disagree about what is running.
 *
 * The value is the child process itself rather than a wrapper record:
 * `Process.isAlive` is already the authoritative answer to "is the gateway up",
 * and a second flag would be one more thing to keep in step with it.
 */
object InstanceRegistry {

    @Volatile
    private var child: Process? = null

    /**
     * When the child was launched, in `elapsedRealtime` terms; zero when it is
     * not running.
     *
     * `elapsedRealtime` rather than `currentTimeMillis`: it is monotonic, so a
     * clock adjustment cannot make the uptime go backwards, and a screen that
     * reads it after a rotation keeps counting from the service's start rather
     * than from its own.
     */
    @Volatile
    private var launchedAt: Long = 0L

    /** The live child, or null when the gateway is not running. */
    val process: Process?
        get() = child?.takeIf { it.isAlive }

    val isRunning: Boolean
        get() = process != null

    /**
     * The host and port the current child was launched with.
     *
     * Recorded at launch rather than read when it is needed. The stop path has
     * to address the child that is running, and the configuration can already
     * have been rewritten by the time it runs: a Set that changes the port
     * writes the new value first, then stops the old child - so reading the
     * config there dialled `0.0.0.0:<new port>`, the request failed, and the
     * stop fell back to destroy(), cutting the SQLite writes the graceful path
     * exists to drain. Measured on device: `shutdown request failed: Failed to
     * connect to /0.0.0.0:20558` while the running child listened on 20557.
     */
    @Volatile
    private var launchedHost: String = ""

    @Volatile
    private var launchedPort: Int = 0

    /** Records a freshly started child, replacing any dead one. */
    fun put(started: Process, host: String, port: Int) {
        synchronized(this) {
            child = started
            launchedAt = android.os.SystemClock.elapsedRealtime()
            launchedHost = host
            launchedPort = port
        }
    }

    /** The address the recorded child answers on, or null when none is known. */
    fun address(): Pair<String, Int>? {
        val host = launchedHost
        val port = launchedPort
        if (host.isEmpty() || port <= 0) return null
        return host to port
    }

    /** Drops the claim. Safe to call when nothing is running. */
    fun remove() {
        synchronized(this) {
            child = null
            launchedAt = 0L
            launchedHost = ""
            launchedPort = 0
        }
    }

    /**
     * Drops the claim only when [exited] is still the recorded child, and
     * reports whether it did.
     *
     * A restart replaces the child while the previous one's waiter thread is
     * still parked in `waitFor()`. An unconditional [remove] from that thread
     * cleared the new child's claim and its `stopSelf()` tore the service down,
     * so the gateway the operator had just restarted into was killed by the
     * process it replaced. Measured on device: `shutdown request answered 200`
     * for the old child, then the new one exited with code 0 seconds later.
     */
    fun removeIfCurrent(exited: Process): Boolean = synchronized(this) {
        if (child !== exited) return@synchronized false
        child = null
        launchedAt = 0L
        launchedHost = ""
        launchedPort = 0
        true
    }

    /** The uptime in `elapsedRealtime` terms, or 0 when it is not running. */
    val startedAt: Long
        get() = if (isRunning) launchedAt else 0L
}
