package go.ninerouter.app

import android.content.Context
import java.io.File

/**
 * Where the gateway's files live, and everything needed to start it.
 *
 * One gateway runs on this device: the operator's own. There is no registry of
 * instances and no port allocation to arbitrate, so the values that used to be
 * read from a per-instance record are read from the same two sources the
 * Settings screen writes — [GatewayConfig] for the bind address, the port and
 * the autostart switches, and [DataDirStore] for the data directory.
 */
object GatewayLaunch {
    /**
     * The cloudflared staging step, replaceable so a test can drive [env]
     * without a 25 MB copy.
     *
     * The seam is the function itself, not its outcome: a replacement
     * answers what [stageCloudflared] answers — the staged directory, or
     * null — and every other part of [env] stays the production code the
     * operator runs.
     */
    internal var staging: (Context) -> String? = ::stageCloudflared

    /** The directory the gateway runs in: its SQLite file, log and token files. */
    fun dataDir(context: Context): File =
        DataDirStore(context.applicationContext).effectiveDir(context.applicationContext)

    /** The log the child's stdout and stderr are appended to. */
    fun logFile(context: Context): File = File(dataDir(context), "gateway.log")

    /** The address this device dials the gateway on, wildcard binds mapped to loopback. */
    fun baseUrl(context: Context): String = GatewayConfig(context).dashboardUrl()

    /**
     * The child's environment.
     *
     * `DATA_DIR`, `HOST` and `PORT` are the three that place the gateway: it
     * resolves its pid file, its log and its SQLite path from `DATA_DIR`, and
     * listens on `PORT`.
     */
    fun env(context: Context): Map<String, String> {
        val app = context.applicationContext
        val dataDir = dataDir(app)
        val config = GatewayConfig(app)
        val env = mutableMapOf(
            "DATA_DIR" to dataDir.absolutePath,
            "HOST" to config.host,
            "PORT" to config.portOrDefault().toString(),
        )
        // The gateway reads LOG_LEVEL once, at init. A debug line is the only
        // thing on the whole tunnel path that says where a probe failed - DNS,
        // or the health request - and a gateway running at info never writes
        // it. Off by default because it is volume, and it only takes effect on
        // the next start.
        if (config.debugLog) {
            env["LOG_LEVEL"] = "debug"
        }
        // No DNS_SERVERS export: grep over the gateway tree finds no reader
        // for the variable, so it was never a resolver seam. The DNS this app
        // does steer is the tunneller's: DnsProxy forwards on 127.0.0.1 to
        // the framework's own nameservers, and cloudflared is started with
        // `--dns-resolver-addrs 127.0.0.1:<port>`.
        // The vault warning at boot is noise on a phone; the master key is
        // either configured or the credentials are stored in the private DB.
        env["ROUTER_MASTER_KEY"] = ""
        // A fresh database receives this credential. The gateway's own fallback
        // is upstream's published one, which the dashboard refuses for remote
        // access.
        env["INITIAL_PASSWORD"] = GatewayDefaults.INITIAL_PASSWORD

        // cloudflared: the gateway resolves it through `exec.LookPath`, then
        // `DATA_DIR/bin/cloudflared`. Neither works on its own here - the APK
        // ships it as `jniLibs/arm64-v8a/libcloudflared.so`, which the
        // installer extracts to `nativeLibraryDir`, and `DATA_DIR` may be an
        // operator-chosen folder on external storage, which is mounted
        // `noexec`. So it is staged into app-private storage and that directory
        // is put on PATH, which is the lookup the gateway tries first.
        val tunnelBin = staging(app)
        if (tunnelBin != null) {
            val inherited = System.getenv("PATH").orEmpty()
            env["PATH"] = if (inherited.isEmpty()) tunnelBin else "$tunnelBin:$inherited"
        }

        // `os.MkdirTemp("", ...)` in the gateway's quick-tunnel path resolves
        // against `$TMPDIR`, and with none set Go falls back to
        // `/data/local/tmp` - a directory an app cannot create in. The tunnel
        // then fails at `mkdir` before cloudflared is ever spawned, which reads
        // as a broken tunnel rather than a missing temp dir.
        env["TMPDIR"] = app.cacheDir.absolutePath

        // cloudflared is a separate process and reads none of the above. With
        // no `/etc/resolv.conf` on Android it dials `[::1]:53`, where nothing
        // listens, so every lookup fails with `connection refused` and the
        // quick tunnel never gets a URL. `TUNNEL_DNS_RESOLVER_ADDRS` is the
        // hook it does read; the port is the forwarder [DnsProxies] keeps up.
        // It is inherited because the gateway spawns cloudflared with no
        // explicit environment of its own.
        DnsProxies.port().takeIf { it > 0 }?.let {
            env["TUNNEL_DNS_RESOLVER_ADDRS"] = "127.0.0.1:$it"
        }
        // Go's crypto/x509 looks for the system CA bundle in the usual Linux
        // paths, and Android ships none of them: it keeps its 138 certificates
        // as individual hashed files under /system/etc/security/cacerts. With
        // no bundle found, every TLS handshake fails with "certificate signed
        // by unknown authority" - which is what happens to the tunnel request
        // once DNS is fixed and it actually connects.
        //
        // `SSL_CERT_DIR` is Go's hook for a directory of hashed certificates,
        // which is exactly that layout. The gateway inherits it too, where it
        // fixes the same failure for its own outbound calls.
        env["SSL_CERT_DIR"] = "/system/etc/security/cacerts"
        return env
    }

    /**
     * Copies the bundled cloudflared into app-private storage and returns the
     * directory holding it, or null when the APK carries none.
     *
     * `filesDir/bin`, not `DATA_DIR/bin`: the gateway may have been pointed at
     * a folder on external storage, and external storage is mounted `noexec`,
     * so a binary there is found and then refused at `exec`. App-private
     * storage is the only place this app can execute a file it wrote.
     *
     * Re-copied when the source's size or mtime differs from the staged
     * copy's: an APK update can ship a cloudflared of exactly the same length
     * (a rebuilt binary with one changed constant does), and a size comparison
     * alone would then keep the old bytes forever. The mtime test is `!=`, not
     * `<`: a reproducible rebuild carries the same length AND the same
     * timestamp as the binary it replaces, which is exactly the equal-length,
     * equal-mtime case a `<` test never re-copies. The installer rewrites the
     * extraction, so its mtime moves on every install; copying 25 MB on every
     * launch would add that cost to every start for no change.
     */
    private fun stageCloudflared(app: Context): String? {
        val source = File(app.applicationInfo.nativeLibraryDir, "libcloudflared.so")
        if (!source.isFile) return null
        val dir = File(app.filesDir, "bin")
        val target = File(dir, "cloudflared")
        if (target.length() != source.length() || target.lastModified() != source.lastModified()) {
            if (!dir.isDirectory && !dir.mkdirs()) return null
            val temp = File(dir, "cloudflared.tmp")
            runCatching {
                source.copyTo(temp, overwrite = true)
                // Carry the source's mtime onto the staged copy: the != test
                // above has to see a fresh copy as equal to the source it
                // mirrors, or every start re-copies.
                temp.setLastModified(source.lastModified())
                // Remove the target first: `renameTo` does not replace an
                // existing file on every filesystem this runs on.
                if (target.exists()) target.delete()
                if (!temp.renameTo(target)) error("rename failed")
                // Only a fresh copy needs the +x bit; re-running chmod on
                // every launch is a syscall for a change that already landed.
                target.setExecutable(true, true)
            }.onFailure {
                temp.delete()
                AppLog.w("GatewayLaunch", "cloudflared staging failed: ${it.message}")
                return null
            }
        }
        return dir.absolutePath
    }
}
