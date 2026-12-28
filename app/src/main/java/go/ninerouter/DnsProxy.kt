package go.ninerouter.app

import java.io.IOException
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * A DNS forwarder, so a Go binary can look up a name on Android.
 *
 * Go's resolver reads `/etc/resolv.conf`. Android has no such file, and `/etc`
 * is read-only even to a rooted shell's app sandbox, so every lookup in a Go
 * process falls through to `[::1]:53` — localhost, where nothing listens — and
 * fails with `connection refused`. That is exactly what `cloudflared` does
 * before it can join a tunnel, which is why a tunnel on this device starts,
 * registers, and then dies on the SRV lookup `region1.v2.argotunnel.com`.
 *
 * The fix is not to make Go read the right file. It is to give Go a nameserver
 * that *works*, on an address Go can reach: `127.0.0.1`, where this forwarder
 * listens, forwarding to the real nameservers the framework reports. The
 * binary it serves is told to use it: cloudflared gets
 * `--dns-resolver-addrs 127.0.0.1:<port>`, and every lookup goes through
 * here instead of to a dead localhost:53. It is the only DNS steer the app
 * has: the gateway reads no nameserver variable, and `cloudflared` is not
 * this repo's binary and takes its resolver from that flag.
 */
class DnsProxy(
    upstreams: List<InetSocketAddress>,
    /**
     * The per-upstream budget, a constructor parameter so a test can shorten
     * the four-second production default: a proxy pointed at a closed port is
     * the one state worth pinning, and waiting four seconds to reach it is the
     * only reason it was never pinned.
     */
    private val timeoutMs: Int = UPSTREAM_TIMEOUT_MS,
) {

    /**
     * The resolvers this forwarder dials, replaced in place by [DnsProxies]
     * when the active network reports a different set. A proxy bound to the
     * network it started on forwards every lookup into a resolver the phone
     * is no longer on, which is the failure the forwarder exists to remove.
     */
    @Volatile
    private var upstreams: List<InetSocketAddress> = upstreams

    /**
     * One unconnected socket per upstream, bought on first use and held for
     * the life of the resolver set. [ask] used to bind and close a socket per
     * lookup — a port bind on the tunnel's critical path for a
     * process-single forwarder that dials the same nameservers for hours
     * (issue #549). [setUpstreams] prunes the sockets of resolvers the phone
     * has left; [stop] closes the rest.
     */
    private val upstreamSockets =
        java.util.concurrent.ConcurrentHashMap<InetSocketAddress, DatagramSocket>()

    /**
     * Points the forwarder at a new resolver set, keeping the socket and the
     * port the consumer was already handed. Rebinding instead would take the
     * port from under a `cloudflared` that is mid-lookup. The forward sockets
     * of resolvers the new set dropped are closed here.
     */
    fun setUpstreams(next: List<InetSocketAddress>) {
        upstreams = next
        val keep = next.toSet()
        upstreamSockets.keys.filter { it !in keep }.forEach { stale ->
            runCatching { upstreamSockets.remove(stale)?.close() }
        }
    }

    private var socket: DatagramSocket? = null

    /**
     * The port to hand to the consumer, and 0 until [start] has bound one.
     *
     * Zero would be "any free port", which is the same thing `bind(null)` asks
     * for — a fixed default risks colliding with whatever else this app runs,
     * and a collision is a silent failure because the consumer just times out.
     */
    var port: Int = 0
        private set

    /**
     * Starts listening. Idempotent.
     *
     * `ReuseAddress` before the bind, so an operator who restarts the tunnel
     * does not wait out a `TIME_WAIT` on the port this forwarder just held.
     * A taken [PORT] falls back to an ephemeral one, because its own contract
     * with the consumer says an unbound proxy is 0 — which is "no
     * nameserver", and the tunnel dies silently on `[::1]:53`.
     */
    fun start(): Result<Int> = runCatching {
        if (socket != null) return@runCatching port
        val server = DatagramSocket(null)
        server.reuseAddress = true
        try {
            server.bind(InetSocketAddress("127.0.0.1", PORT))
        } catch (_: BindException) {
            // Some other listener holds 5353, and a refused bind used to fail
            // the whole start: the consumer got 0, TUNNEL_DNS_RESOLVER_ADDRS
            // was omitted, and cloudflared dialled [::1]:53 again. The port
            // the forwarder actually holds is the answer either way — which
            // is the same thing bind(null) asks for.
            AppLog.w("DnsProxy", "port $PORT is taken; falling back to an ephemeral port")
            server.bind(InetSocketAddress("127.0.0.1", 0))
        }
        socket = server
        port = server.localPort
        Thread({ serve(server) }, "dns-proxy").apply {
            isDaemon = true
            start()
        }
        AppLog.i("DnsProxy", "listening on 127.0.0.1:${server.localPort}")
        port
    }

    fun stop() {
        runCatching { socket?.close() }
        socket = null
        port = 0
        upstreamSockets.values.forEach { runCatching { it.close() } }
        upstreamSockets.clear()
    }

    private fun serve(server: DatagramSocket) {
        val buffer = ByteArray(UDP_LIMIT)
        while (true) {
            // A closed socket throws out of receive, which is the signal to
            // stop rather than an error to survive: an exception thrown out of
            // here would kill the thread and leave the port held by nothing.
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                server.receive(packet)
            } catch (_: IOException) {
                AppLog.i("DnsProxy", "stopped")
                return
            }

            val query = ByteArray(packet.length)
            System.arraycopy(packet.data, 0, query, 0, packet.length)
            try {
                pool.execute { forward(server, query, packet.socketAddress) }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // Saturated, or already shut down: the query is dropped rather
                // than queued behind a burst that already outruns the
                // upstreams. A dropped datagram is retried by the resolver that
                // sent it, which is the cheaper failure here.
                AppLog.i("DnsProxy", "forwarder is saturated; query dropped")
            }
        }
    }

    private fun forward(client: DatagramSocket, query: ByteArray, replyTo: java.net.SocketAddress) {
        val response = resolve(query) ?: return
        val reply = DatagramPacket(response, response.size, replyTo)
        runCatching { client.send(reply) }
    }

    /**
     * Asks each upstream in turn, returning the first usable answer.
     *
     * Tried in order and not in parallel, because the cost of a lookup is
     * paid by a process that is already trying to connect, and the first
     * nameserver is the one the framework prefers — the rest are only reached
     * when it is unreachable, the case a phone on a captive network or a dead
     * link actually hits.
     *
     * When every upstream fails, one warning is written naming the last one
     * tried and its throwable. The class doc promises exactly this diagnostic:
     * a tunnel that dies on the SRV lookup was previously silent, because
     * [ask] swallowed its timeouts and IO errors into `null` and the caller had
     * nothing to report. `null` is still the answer — the forwarder has no
     * reply to give — it is simply no longer the only thing it gives.
     */
    internal fun resolve(query: ByteArray): ByteArray? {
        var lastFailed: Pair<InetSocketAddress, Throwable>? = null
        for (upstream in upstreams) {
            val attempt = ask(upstream, query)
            attempt.answer?.let { return it }
            attempt.failure?.let { lastFailed = upstream to it }
        }
        lastFailed?.let { (upstream, failure) ->
            AppLog.w("DnsProxy", "no upstream answered; last tried $upstream", failure)
        }
        return null
    }

    /**
     * One upstream's attempt: the answer it gave, or why there was none.
     *
     * The throwable travels rather than being logged per attempt, because an
     * intermediate failure is expected — that is what the remaining upstreams
     * are for — and one line per unreachable nameserver would be a burst on a
     * captive network rather than a diagnosis.
     */
    private class Attempt(val answer: ByteArray?, val failure: Throwable?)

    private fun ask(upstream: InetSocketAddress, query: ByteArray): Attempt {
        // One socket per upstream, held for the resolver set's life: the bind
        // used to be paid per lookup, on the tunnel's critical path, for a
        // forwarder that dials the same nameservers for hours (#549). The
        // socket stays unconnected, so the transaction-id check below remains
        // the only thing standing between a lookup and a spoofed answer.
        val socket = upstreamSockets.computeIfAbsent(upstream) {
            DatagramSocket().apply { soTimeout = timeoutMs }
        }
        return try {
            // The socket is shared by every forward to this upstream, and an
            // unconnected socket hands whichever reply arrives first to
            // whichever thread is listening: two concurrent queries would
            // trade answers and both fail the transaction-id check below.
            // One query at a time per socket.
            synchronized(socket) {
                socket.send(
                    DatagramPacket(query, query.size, upstream),
                )
                val buffer = ByteArray(UDP_LIMIT)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val answer = ByteArray(packet.length).also {
                    System.arraycopy(packet.data, 0, it, 0, packet.length)
                }
                // The socket is unconnected and bound to an ephemeral port, so any
                // process that guesses the port can answer for the name this
                // forwarder resolves — and cloudflared would then dial an address
                // an attacker chose. A valid resolver echoes the transaction id
                // and the question; anything else is not an answer to this query.
                if (!dnsAnswerMatches(query, answer)) {
                    discard(upstream, socket)
                    return@synchronized Attempt(null, null)
                }
                Attempt(answer, null)
            }
        } catch (e: SocketTimeoutException) {
            // A reply that arrives after the timeout stays buffered in the
            // reused socket and would be consumed as a mismatch by the *next*
            // query — losing two lookups per slow resolver where the old
            // per-lookup bind lost one. Drop the socket so the next query
            // rebuilds a clean one; the resolver that timed out is retried.
            discard(upstream, socket)
            Attempt(null, e)
        } catch (e: IOException) {
            discard(upstream, socket)
            Attempt(null, e)
        }
    }

    /**
     * Drops [socket] from the resolver's entry so the next [ask] rebuilds one,
     * unless a concurrent query already replaced it. Closing a socket another
     * thread is mid-query on surfaces there as an IOException, which that query
     * already treats as a failed attempt — self-healing, no crash.
     */
    private fun discard(upstream: InetSocketAddress, socket: DatagramSocket) {
        if (upstreamSockets.remove(upstream, socket)) {
            runCatching { socket.close() }
        }
    }

    companion object {
        /** A DNS header carries the two-byte transaction id this check reads. */
        private const val DNS_HEADER_BYTES = 12

    /**
    * Whether [response] is an answer to [query]: the transaction id (the
    * first two bytes) and the question section must be echoed back.
    *
    * DNS over UDP has no authentication of its own, and this forwarder's
    * socket is unconnected and bound to an ephemeral port. Without this
    * check the first datagram to arrive is trusted — a process that
    * guesses the port can answer for `region1.v2.argotunnel.com` and aim
    * `cloudflared` at an address of its choosing, with everything
    * downstream (TLS for the tunnel edge) resting on a name resolved from
    * an unauthenticated packet. A valid resolver always echoes the id.
    */
    internal fun dnsAnswerMatches(query: ByteArray, response: ByteArray): Boolean {
    // A response shorter than the header cannot carry an id.
    if (response.size < DNS_HEADER_BYTES) return false
    if (query.size < DNS_HEADER_BYTES) return false
    // A response shorter than the query cannot carry the whole question, and
    // a prefix of it compares equal to itself: the question runs to the first
    // zero label, so a datagram that echoes the header and one label of the
    // name is not an answer to the question that was asked. The original
    // range stopped at the response's own length, which made exactly that
    // datagram match.
    if (response.size < query.size) return false
    if (response[0] != query[0] || response[1] != query[1]) return false
    // The question runs from the end of the header to the first zero
    // label (the root), then qtype/qclass (4 bytes). Comparing it stops
    // an answer for a different question that happens to reuse the id.
    if (!response.copyOfRange(DNS_HEADER_BYTES, query.size)
    .contentEquals(query.copyOfRange(DNS_HEADER_BYTES, query.size))
    ) {
    return false
    }
    return true
        }

        /** Well clear of 53, which the system owns, and of the panel's range. */
        const val PORT = 5353


        /**
         * A query's answer is bounded by the query it answers, and the largest
         * a classic DNS datagram carries is 512. 1 KiB leaves room for the
         * EDNS0 padding a modern resolver sends, and nothing more: a buffer
         * that over-allocates is paid on every packet.
         */
        private const val UDP_LIMIT = 1024
        /**
         * Short, because this runs on a tunnel's critical path: cloudflared is
         * trying to connect, and a nameserver that has not answered in four
         * seconds is not going to answer through this phone.
         */
        private const val UPSTREAM_TIMEOUT_MS = 4_000


        /**
         * How many forwards may run at once.
         *
         * A cached pool made one thread per datagram: cloudflared dials a
         * resolver set in parallel when a tunnel joins, and every query in that
         * burst bought a thread the proxy never reclaimed. Four is more than a
         * phone's upstreams can answer concurrently, and the rest wait in the
         * pool's queue.
         */
        private const val POOL_SIZE = 4

        private val pool = java.util.concurrent.Executors.newFixedThreadPool(POOL_SIZE)
    }
}
/** The proxy the process owns, started when a tunnel needs a nameserver. */
object DnsProxies {

    private val proxy = java.util.concurrent.atomic.AtomicReference<DnsProxy?>(null)

    /** The set the live forwarder was built from, so a change can be seen. */
    private val upstreams =
        java.util.concurrent.atomic.AtomicReference<List<InetSocketAddress>>(emptyList())

    /**
     * Starts the forwarder if it is not already listening, and reports its port.
     *
     * The upstreams come from the framework — the nameservers of the network
     * that is *currently* active — rather than a hardcoded `8.8.8.8`. A phone
     * behind a carrier NAT, a VPN, or a network that resolves its own private
     * zones needs those nameservers, not Google's: pointing every query at
     * 8.8.8.8 would fix the public lookup and silently break a private one.
     *
     * A forwarder that is already listening is not returned unchallenged: the
     * network is asked again and the set it reports is compared with the one
     * this forwarder is dialling. A WiFi→cellular switch changes that set while
     * the process lives on, and the forwarder is a process-lifetime singleton —
     * so without the comparison it keeps forwarding to a resolver the phone has
     * left, and every lookup `cloudflared` makes fails with `connection
     * refused`, which reads as a broken tunnel (§4.3).
     *
     * The framework reporting *nothing* — no active network, or one without
     * NET_CAPABILITY_INTERNET — is not a change. Stopping the forwarder there
     * would hand a running tunnel a port where nothing listens.
     */
    fun ensureRunning(context: android.content.Context): Int {
        val running = proxy.get()
        val current = parseUpstreams(activeDnsServers(context))
        if (running == null) {
            if (current.isEmpty()) return 0

            val fresh = DnsProxy(current)
            val result = fresh.start()
            if (result.isSuccess) {
                upstreams.set(current)
                proxy.set(fresh)
            }
            return result.getOrDefault(0)
        }
        if (current.isNotEmpty() && needsRefresh(current, upstreams.get())) {
            AppLog.i("DnsProxies", "resolver set changed: ${upstreams.get()} -> $current")
            running.setUpstreams(current)
            upstreams.set(current)
        }
        return running.port
    }

    fun port(): Int = proxy.get()?.port ?: 0

    fun stopAll() {
        proxy.getAndSet(null)?.stop()
        upstreams.set(emptyList())
    }
}

/** The port a resolver reported without one is assumed to listen on. */
private const val DNS_PORT = 53

private val IPV4_LITERAL = Regex("""^\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}$""")

/** Eight hex groups with at most one `::`, per RFC 4291's canonical syntax.
 *
 *  shortcut: no dotted v4-in-v6 tail (`::ffff:1.2.3.4`) and no `%scope`
 *  suffix — neither appears in a nameserver list, and both would otherwise
 *  make the literal check guess at what `getByName` accepts.
 */
private val IPV6_LITERAL = Regex(
    """^(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}$""" +
        """|^(?:[0-9A-Fa-f]{1,4}:){1,7}:$""" +
        """|^(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4}$""" +
        """|^(?:[0-9A-Fa-f]{1,4}:){1,5}(?::[0-9A-Fa-f]{1,4}){1,2}$""" +
        """|^(?:[0-9A-Fa-f]{1,4}:){1,4}(?::[0-9A-Fa-f]{1,4}){1,3}$""" +
        """|^(?:[0-9A-Fa-f]{1,4}:){1,3}(?::[0-9A-Fa-f]{1,4}){1,4}$""" +
        """|^(?:[0-9A-Fa-f]{1,4}:){1,2}(?::[0-9A-Fa-f]{1,4}){1,5}$""" +
        """|^[0-9A-Fa-f]{1,4}:(?::[0-9A-Fa-f]{1,4}){1,6}$""" +
        """|^:(?::[0-9A-Fa-f]{1,4}){1,7}$""" +
        """|^::$""",
)

/** Whether [host] is spelled as an IP literal — v4, or v6 unbracketed.
 *
 *  A hostname must never reach `getByName`: it would dial the resolver over
 *  the network, and this function is the offline gate the JVM test pins (§7).
 */
private fun isIpLiteral(host: String): Boolean =
    if (host.contains(':')) {
        IPV6_LITERAL.matches(host)
    } else {
        IPV4_LITERAL.matches(host) && host.split('.').none { it.toInt() > 255 }
    }

/**
 * Reads the framework's resolver list as the forwarder's upstreams.
 *
 * Commas *and* whitespace separate it: the framework writes a comma-separated
 * list, and the same value typed or pasted by an operator arrives with spaces
 * or newlines in it. The port is kept — dropping it, as this code did until the
 * refresh existed, meant a resolver the network reported on any port but 53 was
 * dialled on 53 anyway, which is a timeout rather than a name error. A token
 * whose port is not a number is dropped rather than defaulted, for the same
 * reason.
 *
 * An IPv4 literal, or a bracketed IPv6 literal, and because `getByName`
 * resolves a *hostname* over the network: the gate is what keeps this
 * function, and the JVM test that pins it, offline (§7). The brackets are
 * what `formatDnsServers` emits for an IPv6 resolver, and a bare v6 token
 * stays rejected: its colons would otherwise be read as the port separator.
 */
internal fun parseUpstreams(raw: String): List<InetSocketAddress> =
    raw.split(',', ' ', '\t', '\n', '\r')
        .mapNotNull { token ->
            val trimmed = token.trim()
            val host: String
            val portText: String
            if (trimmed.startsWith("[")) {
                // [addr]:53 — the v6 colons below the bracket are the address's
                // own; the port sits after the ']'.
                val end = trimmed.indexOf(']')
                if (end < 0) return@mapNotNull null
                host = trimmed.substring(1, end)
                portText = trimmed.substring(end + 1).removePrefix(":").ifEmpty { DNS_PORT.toString() }
            } else {
                host = trimmed.substringBefore(':')
                portText = trimmed.substringAfter(':', DNS_PORT.toString())
            }
            val port = portText.toIntOrNull()
            if (port == null || port !in 1..65535) return@mapNotNull null
            if (!isIpLiteral(host)) return@mapNotNull null
            InetSocketAddress(InetAddress.getByName(host), port)
        }

/**
 * Whether the resolver set [current] differs from the set [cached], as sets.
 *
 * A WiFi→cellular switch reports different nameservers while the process lives
 * on. The forwarder captured them once, at the first start, and is a
 * process-lifetime singleton — so this comparison is the only thing standing
 * between the phone's new network and a forwarder dialling the old one, where
 * every `cloudflared` lookup refuses.
 *
 * Order is not a change: the framework lists the resolvers of the same network
 * in its own order, and the same resolvers in a different order are the same
 * set.
 */
internal fun needsRefresh(
    current: List<InetSocketAddress>,
    cached: List<InetSocketAddress>,
): Boolean = current.toSet() != cached.toSet()
