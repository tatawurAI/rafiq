package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.PortCheck
import ai.tatawur.rafiq.bridge.net.SessionPort
import ai.tatawur.rafiq.bridge.net.SessionPorts
import ai.tatawur.rafiq.bridge.server.AuditLog
import ai.tatawur.rafiq.bridge.server.ConnectionRegistry
import ai.tatawur.rafiq.bridge.server.TailscaleIdentityCheck
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The limits of [PreviewProxy], from ADR 0015 ("Limits"), with the ones the ADR leaves open set here.
 *
 * @property maxUpstream upstream connections open at once per preview.
 * @property maxHeadBytes the largest request head.
 * @property responseTimeout how long the dev server may take to start its answer.
 * @property idleTimeout how long a WebSocket or a streamed answer may go without a byte in either direction.
 * @property headTimeout how long a client has, from the moment it connects, to send its whole request head. An
 *   absolute deadline, so trickling one byte at a time does not extend it.
 * @property bodyTimeout how long a client has to send a request body, from the end of its head. Absolute too.
 * @property connectTimeout how long connecting to the dev server may take.
 * @property recheckEvery how often, at most, the port's owner is checked again before a new upstream connection.
 * @property maxClients client connections open at once across every slot of the bridge, before any gate, so a flood
 *   on one slot cannot take more than this and slow clients cannot take the bridge's threads.
 */
data class ProxyLimits(
    val maxUpstream: Int = MAX_UPSTREAM,
    val maxHeadBytes: Int = MAX_HEAD_BYTES,
    val responseTimeout: Duration = 60.seconds,
    val idleTimeout: Duration = 5.minutes,
    val headTimeout: Duration = 10.seconds,
    val bodyTimeout: Duration = 10.minutes,
    val connectTimeout: Duration = 3.seconds,
    val recheckEvery: Duration = 1.seconds,
    val maxClients: Int = MAX_CLIENTS,
) {
    private companion object {
        const val MAX_UPSTREAM = 32
        const val MAX_HEAD_BYTES = 16 * 1024
        const val MAX_CLIENTS = 64
    }
}

/**
 * The reverse proxy of each preview slot (ADR 0015, "What the proxy does with every other request").
 *
 * Every slot's `127.0.0.1:<local port>`, which `tailscale serve` publishes as `https://<host>:<public port>`, is
 * bound by [bind] when the bridge starts and stays bound until it stops, so no other process can take the port while
 * the slot is idle. [open] points a slot at a preview and [close] points it at nothing: an idle slot answers 503 with
 * no body. Each client has [ProxyLimits.headTimeout] from its connection to send its head, or gets 408. Every request
 * to a live slot passes, in this order:
 *
 * 1. `Host` is exactly the preview's `<host>:<public port>`, or 421. This stops DNS rebinding.
 * 2. With `RAFIQ_TAILSCALE_LOGIN`, the `Tailscale-User-Login` header names that login, or 403.
 * 3. `Sec-Fetch-Site` is present, once, and is `same-origin` or `none`, or 403. Cookies do not isolate ports, so
 *    this is what keeps one preview's page, or any other site, from using a preview cookie.
 * 4. An `Origin`, when sent, is the preview's own origin, or 403.
 * 5. `/__rafiq/enter?ticket=...` swaps a ticket for the cookie `__Host-rafiq_pv_<public port>` and answers 303 to
 *    the path the ticket was issued for ([PreviewPath]), `/` by default, so the ticket leaves the address bar.
 *    Any other `/__rafiq/` path is 404 and never forwarded.
 * 6. Everything else needs a cookie of this preview whose device is active in the device store right now, or 403.
 *
 * Only then is the request forwarded, to the loopback address [SessionPorts.check] returned, as a literal, with no
 * DNS and no proxy, after a fresh check that the port is still the session's ([ProxyLimits.recheckEvery]). A port
 * that is not gets 502 and the preview ends through [onPortLost]. A check that cannot tell, because a tool failed or
 * timed out, gets 502 too, but the preview stays and the next request checks again.
 *
 * On the way: `Host` becomes `localhost:<dev port>`, the preview's own `Origin` becomes `http://localhost:<dev
 * port>`, and the `__Host-rafiq_pv_*` cookies, every `Tailscale-*`, `X-Forwarded-*` and `Forwarded` header, and
 * hop-by-hop headers are removed. A chunked body goes up with plain chunk sizes and no trailers. Only a
 * `websocket` upgrade is forwarded; after the dev server's 101 the two sockets are joined. Back: a `Location` on
 * the dev port of `localhost`, `127.0.0.1` or `[::1]`, absolute or protocol-relative, becomes the public origin, a
 * `Set-Cookie` named
 * `__Host-rafiq_*` is dropped, and others lose their `Domain`. Redirects are passed on, never followed. Each
 * connection carries one request (`Connection: close`), so no second request on it can skip the gate.
 *
 * Every forwarded connection is registered under its device in [connections], so revoking the device closes it.
 * No line this class logs holds a ticket, a cookie, a request target or a header value.
 *
 * @param audit records each ticket swapped for a cookie, and each refused, by reason.
 * @param deviceActive true when the device exists and is not revoked, asked of the device store on each request.
 * @param identity the Tailscale login check, or null without `RAFIQ_TAILSCALE_LOGIN`.
 * @param onPortLost ends a preview whose port is no longer the session's.
 * @param dispatcher runs the blocking socket work. Virtual threads by default.
 * @param acceptClient takes the next client from a slot's server socket. Tests make it fail.
 */
@Suppress("TooManyFunctions", "LongParameterList") // A function per step of a request; each part is replaceable.
class PreviewProxy(
    private val tickets: PreviewTickets,
    private val ports: SessionPorts,
    private val deviceActive: suspend (deviceId: String) -> Boolean,
    private val connections: ConnectionRegistry,
    private val audit: AuditLog,
    private val identity: TailscaleIdentityCheck?,
    private val onPortLost: suspend (previewId: String) -> Unit,
    private val scope: CoroutineScope,
    private val host: String,
    private val limits: ProxyLimits = ProxyLimits(),
    private val dispatcher: CoroutineDispatcher = Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher(),
    private val now: () -> Long = System::currentTimeMillis,
    private val nanos: () -> Long = System::nanoTime,
    private val log: (String) -> Unit = { logger.info(it) },
    private val acceptClient: (ServerSocket) -> Socket = ServerSocket::accept,
) : SlotListeners {
    /** A slot's listener, bound for the bridge's lifetime, and the preview it serves right now, if any. */
    private inner class Listener(
        val slot: PreviewSlot,
        val server: ServerSocket,
    ) {
        @Volatile var served: Served? = null
    }

    /** One preview on its slot, and everything open for it. */
    private inner class Served(
        val preview: Preview,
    ) {
        val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
        val upstream = Semaphore(limits.maxUpstream)
        val cookieName = COOKIE_PREFIX + preview.slot.publicPort
        val hostHeader = "$host:${preview.slot.publicPort}"

        @Volatile var lastCheck: Pair<Long, SessionPort>? = null

        fun closeAll() = sockets.forEach { it.closeQuietly() }
    }

    private val listeners = ConcurrentHashMap<PreviewSlot, Listener>()

    /** When each open preview last had a request through its gate, or opened, in [now]'s milliseconds. */
    private val lastUsed = ConcurrentHashMap<String, Long>()

    /**
     * When [previewId] last had a request through the gate, or when it opened if it has had none. Null when it is not
     * open here. Only a request forwarded with a valid cookie, or a ticket swapped for one, counts. A refused request
     * does not, a refused ticket at the enter path included, and neither does traffic on a WebSocket already open,
     * so a page left open in a pocket still goes idle and nobody without a ticket can keep one open.
     */
    fun lastUsedAt(previewId: String): Long? = lastUsed[previewId]

    /** Records a use of [preview] now, unless it has closed. */
    private fun used(preview: Preview) {
        lastUsed.computeIfPresent(preview.id) { _, _ -> now() }
    }

    /** Client connections open across every slot. */
    private val clients = Semaphore(limits.maxClients)

    /**
     * Binds every slot's local port and starts serving it, when the bridge starts. A port that cannot be bound, for
     * example because another program holds it, is skipped with one line to [warn] naming `RAFIQ_PREVIEW_SLOTS` and
     * the port, so one busy port costs one slot and never the bridge's start (ADR 0015, "Detection").
     *
     * @return the slots that are bound and served, in the order given.
     */
    fun bind(
        slots: List<PreviewSlot>,
        warn: (String) -> Unit = { logger.warn(it) },
    ): List<PreviewSlot> =
        slots.filter { slot ->
            val server =
                try {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(LOOPBACK, slot.localPort), BACKLOG)
                    }
                } catch (failure: IOException) {
                    warn(
                        "${PreviewSettings.SLOTS} names local port ${slot.localPort}, which cannot be bound on " +
                            "127.0.0.1 (${failure.javaClass.simpleName}). Is another program using it? The slot " +
                            "${slot.publicPort} is skipped until the bridge restarts.",
                    )
                    return@filter false
                }
            val listener = Listener(slot, server)
            listeners[slot] = listener
            scope.launch(dispatcher) { accept(listener) }
            true
        }

    override fun open(preview: Preview): Boolean {
        val listener = listeners[preview.slot] ?: return false
        listener.served?.closeAll()
        listener.served = Served(preview)
        lastUsed[preview.id] = now()
        return true
    }

    override fun close(preview: Preview) {
        lastUsed.remove(preview.id)
        val listener = listeners[preview.slot] ?: return
        val served = listener.served?.takeIf { it.preview.id == preview.id } ?: return
        // The port stays bound: only the preview's connections go.
        listener.served = null
        served.closeAll()
    }

    /** Closes every listener and socket, when the bridge stops. */
    fun closeAll() {
        listeners.values.forEach {
            it.served?.closeAll()
            it.server.closeQuietly()
        }
        listeners.clear()
    }

    /** When an accept last failed and was logged, for [acceptFailed]. */
    private val lastAcceptWarningMs = AtomicLong(Long.MIN_VALUE)

    private suspend fun accept(listener: Listener) =
        coroutineScope {
            while (true) {
                val client = nextClient(listener) ?: return@coroutineScope
                if (!clients.tryAcquire()) {
                    client.closeQuietly()
                    continue
                }
                launch {
                    try {
                        serve(listener, client)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IOException) {
                        // A peer that went away or broke the protocol. Nothing to answer and nothing to log.
                    } finally {
                        client.closeQuietly()
                        clients.release()
                    }
                }
            }
        }

    // The refused ticket swaps audited in the current minute, across every slot.
    private val refusalAudits = AtomicLong(0)
    private val refusalWindowMs = AtomicLong(Long.MIN_VALUE)

    /**
     * Audits a refused ticket swap, by its reason, never the ticket. At most [MAX_REFUSAL_AUDITS] a minute across
     * every slot, so a client spraying tickets cannot flood the audit log.
     */
    private fun auditRefusal(
        preview: Preview,
        refused: Redemption.Refused,
    ) {
        val nowMs = now()
        val window = refusalWindowMs.get()
        if ((window == Long.MIN_VALUE || nowMs - window >= MINUTE_MS) && refusalWindowMs.compareAndSet(window, nowMs)) {
            refusalAudits.set(0)
        }
        if (refusalAudits.incrementAndGet() > MAX_REFUSAL_AUDITS) return
        audit.preview(refused.deviceId ?: UNKNOWN_DEVICE, preview.sessionId, preview.id, preview.port, refused.reason)
    }

    /**
     * The next client of [listener], or null once its server socket is closed by [closeAll]. Any other failure, such
     * as running out of file descriptors, may pass, so it is logged and tried again after a short pause.
     */
    private suspend fun nextClient(listener: Listener): Socket? {
        while (true) {
            try {
                return acceptClient(listener.server)
            } catch (failure: IOException) {
                if (listener.server.isClosed) return null
                acceptFailed(listener.slot, failure)
                delay(ACCEPT_RETRY)
            }
        }
    }

    /** Logs a failed accept on [slot], at most once a minute across every slot. */
    private fun acceptFailed(
        slot: PreviewSlot,
        failure: IOException,
    ) {
        val nowMs = now()
        val last = lastAcceptWarningMs.get()
        val due = last == Long.MIN_VALUE || nowMs - last >= ACCEPT_WARNING_INTERVAL_MS
        if (due && lastAcceptWarningMs.compareAndSet(last, nowMs)) {
            log("Preview slot ${slot.publicPort} could not accept a connection (${failure.javaClass.simpleName}).")
        }
    }

    @Suppress("ReturnCount") // A return where the connection ends early: no head, a bad one, or an idle slot.
    private suspend fun serve(
        listener: Listener,
        client: Socket,
    ) {
        val input = DeadlineInput(client, BufferedInputStream(client.getInputStream()), nanos)
        input.within(limits.headTimeout)
        val output = client.getOutputStream()
        val slotName = "slot ${listener.slot.publicPort}"
        val head =
            try {
                HttpMessage.readRequest(input, limits.maxHeadBytes) ?: return
            } catch (bad: BadMessage) {
                refuse(slotName, output, bad.status, "malformed request")
                return
            } catch (_: SocketTimeoutException) {
                refuse(slotName, output, REQUEST_TIMEOUT, "head not sent in time")
                return
            }
        val served = listener.served
        if (served == null) {
            refuse(slotName, output, UNAVAILABLE, "no preview on this slot", body = false)
            return
        }
        served.sockets += client
        try {
            // A preview that ended between the read and now has already closed its sockets, so do not add one.
            if (listener.served !== served) return
            val decision = gate(served, head, client.inetAddress)
            if (decision is Decision.Forward) used(served.preview)
            when (decision) {
                is Decision.Refuse -> refuse(served.preview.id, output, decision.status, decision.reason)
                is Decision.Enter -> enter(served, head, output)
                is Decision.Forward -> forward(served, head, decision.deviceId, client, input, output)
            }
        } finally {
            served.sockets -= client
        }
    }

    private sealed interface Decision {
        data class Refuse(
            val status: Int,
            val reason: String,
        ) : Decision

        data object Enter : Decision

        data class Forward(
            val deviceId: String,
        ) : Decision
    }

    @Suppress("ReturnCount") // One return per gate, in the order the class KDoc lists them.
    private suspend fun gate(
        slot: Served,
        head: RequestHead,
        peer: InetAddress,
    ): Decision {
        val hosts = head.all("Host")
        if (hosts.size != 1 || !hosts.single().equals(slot.hostHeader, ignoreCase = true)) {
            return Decision.Refuse(MISDIRECTED, "host")
        }
        if (identity != null) {
            val verdict = identity.inspect("/", peer.hostAddress, head.all(TailscaleIdentityCheck.LOGIN_HEADER))
            if (verdict is TailscaleIdentityCheck.Verdict.Rejected) return Decision.Refuse(FORBIDDEN, "identity")
        }
        val site = head.all("Sec-Fetch-Site")
        if (site.size != 1 ||
            site.single().lowercase() !in ALLOWED_SITES
        ) {
            return Decision.Refuse(FORBIDDEN, "fetch site")
        }
        val origins = head.all("Origin")
        if (origins.size > 1 || origins.any { !it.equals(slot.preview.origin, ignoreCase = true) }) {
            return Decision.Refuse(FORBIDDEN, "origin")
        }
        if (head.path == ENTER_PATH) return Decision.Enter
        if (head.path.startsWith(RESERVED_PREFIX)) return Decision.Refuse(NOT_FOUND, "reserved path")
        val device =
            cookies(head, slot.cookieName).firstNotNullOfOrNull { tickets.deviceFor(it, slot.preview.id) }
                ?: return Decision.Refuse(FORBIDDEN, "no valid cookie")
        if (!deviceActive(device)) return Decision.Refuse(FORBIDDEN, "device not active")
        return Decision.Forward(device)
    }

    /**
     * `GET /__rafiq/enter?ticket=...`: a valid ticket becomes the cookie, then 303 to the ticket's path. The path was
     * checked by [PreviewPath] when the ticket was issued, and is not logged or audited.
     */
    private suspend fun enter(
        slot: Served,
        head: RequestHead,
        output: OutputStream,
    ) {
        val query =
            head.target
                .substringAfter('?', "")
                .split('&')
                .filter(String::isNotEmpty)
        val ticket =
            query
                .singleOrNull()
                ?.takeIf { head.method == "GET" && it.startsWith("ticket=") }
                ?.removePrefix("ticket=")
        val swapped =
            ticket?.let { tickets.swap(it, slot.preview.id, deviceActive) }
                ?: Redemption.Refused(Redemption.MISSING, null)
        if (swapped is Redemption.Refused) {
            auditRefusal(slot.preview, swapped)
            refuse(slot.preview.id, output, FORBIDDEN, "ticket refused")
            return
        }
        val granted = swapped as Redemption.Granted
        val cookie = granted.cookie
        used(slot.preview)
        HttpMessage.writeHead(
            output,
            "HTTP/1.1 303 See Other",
            listOf(
                Header("Location", granted.path),
                Header("Set-Cookie", "${slot.cookieName}=${cookie.value}; Secure; HttpOnly; SameSite=Strict; Path=/"),
                Header("Cache-Control", "no-store"),
                Header("Referrer-Policy", "no-referrer"),
                Header("Content-Length", "0"),
                Header("Connection", "close"),
            ),
        )
        audit.preview(cookie.deviceId, slot.preview.sessionId, slot.preview.id, slot.preview.port, "entered")
    }

    @Suppress("LongParameterList", "ReturnCount") // The request and the client's ends; a return per refusal.
    private suspend fun forward(
        slot: Served,
        head: RequestHead,
        deviceId: String,
        client: Socket,
        input: DeadlineInput,
        output: OutputStream,
    ) {
        val framing =
            try {
                HttpBody.requestFraming(head)
            } catch (bad: BadMessage) {
                refuse(slot.preview.id, output, bad.status, "framing")
                return
            }
        val upgrade = isWebSocketUpgrade(head)
        if (upgrade && framing != HttpBody.Framing.None) {
            refuse(slot.preview.id, output, BAD_REQUEST, "upgrade with a body")
            return
        }
        if (!slot.upstream.tryAcquire()) {
            refuse(slot.preview.id, output, UNAVAILABLE, "too many connections")
            return
        }
        try {
            val target =
                when (val check = recheck(slot)) {
                    is Recheck.Target -> {
                        check.port
                    }

                    Recheck.Unsure -> {
                        refuse(slot.preview.id, output, BAD_GATEWAY, "port owner could not be checked")
                        return
                    }

                    Recheck.Lost -> {
                        refuse(slot.preview.id, output, BAD_GATEWAY, "port no longer the session's")
                        onPortLost(slot.preview.id)
                        return
                    }
                }
            val upstream = connect(target)
            if (upstream == null) {
                refuse(slot.preview.id, output, BAD_GATEWAY, "dev server unreachable")
                return
            }
            slot.sockets += upstream
            val registration =
                connections.register(deviceId, CONNECTION_KIND) { _ ->
                    client.closeQuietly()
                    upstream.closeQuietly()
                }
            try {
                exchange(slot, head, framing, upgrade, client, input, output, upstream)
            } finally {
                registration.close()
                slot.sockets -= upstream
                upstream.closeQuietly()
            }
        } finally {
            slot.upstream.release()
        }
    }

    /** What a recheck of the port's owner found. */
    private sealed interface Recheck {
        data class Target(
            val port: SessionPort,
        ) : Recheck

        /** The tools failed or timed out. Says nothing about the port, so the preview stays. */
        data object Unsure : Recheck

        /** Another process holds the port, or nothing does. The preview ends. */
        data object Lost : Recheck
    }

    /** The port's owner, from a fresh check at most every [ProxyLimits.recheckEvery]. Only a pass is reused. */
    private suspend fun recheck(slot: Served): Recheck {
        val at = now()
        slot.lastCheck?.let { (checkedAt, port) ->
            if (at - checkedAt < limits.recheckEvery.inWholeMilliseconds) return Recheck.Target(port)
        }
        return when (val check = ports.check(slot.preview.sessionId, slot.preview.port)) {
            is PortCheck.Eligible -> Recheck.Target(check.port).also { slot.lastCheck = at to check.port }
            PortCheck.Unknown -> Recheck.Unsure
            else -> Recheck.Lost
        }
    }

    private fun connect(target: SessionPort): Socket? {
        // NO_PROXY: whatever the JVM's proxy settings say, the connection goes straight to the loopback literal.
        val socket = Socket(Proxy.NO_PROXY)
        return try {
            socket.connect(
                InetSocketAddress(target.address, target.port),
                limits.connectTimeout.inWholeMilliseconds.toInt(),
            )
            socket
        } catch (_: IOException) {
            socket.closeQuietly()
            null
        }
    }

    @Suppress("LongParameterList") // Both connections and the request decisions already made.
    private suspend fun exchange(
        slot: Served,
        head: RequestHead,
        framing: HttpBody.Framing,
        upgrade: Boolean,
        client: Socket,
        clientIn: DeadlineInput,
        clientOut: OutputStream,
        upstream: Socket,
    ) = coroutineScope {
        try {
            relay(slot, head, framing, upgrade, client, clientIn, clientOut, upstream)
        } finally {
            // Unblocks the body copy, which may still wait on the client. Output first, so the answer is not cut.
            quietly { client.shutdownOutput() }
            client.closeQuietly()
            upstream.closeQuietly()
        }
    }

    @Suppress("LongParameterList", "LongMethod", "ReturnCount") // One whole exchange, top to bottom.
    private suspend fun CoroutineScope.relay(
        slot: Served,
        head: RequestHead,
        framing: HttpBody.Framing,
        upgrade: Boolean,
        client: Socket,
        clientIn: DeadlineInput,
        clientOut: OutputStream,
        upstream: Socket,
    ) {
        val upIn = BufferedInputStream(upstream.getInputStream())
        val upOut = upstream.getOutputStream()
        HttpMessage.writeHead(upOut, "${head.method} ${head.target} HTTP/1.1", requestHeaders(slot, head, upgrade))
        val activity = AtomicLong(now())
        val idleMs = limits.idleTimeout.inWholeMilliseconds
        client.soTimeout = idleMs.toInt()
        // The body goes up while the answer comes down, so a server that answers early does not deadlock. It has an
        // absolute deadline, so a body sent a byte at a time cannot hold the connection.
        clientIn.within(limits.bodyTimeout)
        val body =
            launch {
                try {
                    HttpBody.copy(framing, clientIn, upOut, plainChunks = true) { activity.set(now()) }
                } catch (_: SocketTimeoutException) {
                    // Out of time: the dev server is still waiting for the rest, so end the exchange now.
                    client.closeQuietly()
                    upstream.closeQuietly()
                } catch (_: IOException) {
                    // The client went away, or the dev server answered and closed early. The answer decides.
                }
            }
        upstream.soTimeout = limits.responseTimeout.inWholeMilliseconds.toInt()
        var response =
            try {
                HttpMessage.readResponse(upIn, MAX_RESPONSE_HEAD)
            } catch (_: SocketTimeoutException) {
                body.cancel()
                refuse(slot.preview.id, clientOut, GATEWAY_TIMEOUT, "dev server did not answer")
                return
            } catch (bad: BadMessage) {
                body.cancel()
                refuse(slot.preview.id, clientOut, bad.status, "bad answer from dev server")
                return
            }
        // Interim answers (100 Continue, 103 Early Hints) are passed on, and the real answer follows.
        while (response.status in INFORMATIONAL && response.status != SWITCHING) {
            HttpMessage.writeHead(clientOut, statusLine(response), responseHeaders(slot, response, upgrade = false))
            response = HttpMessage.readResponse(upIn, MAX_RESPONSE_HEAD)
        }
        upstream.soTimeout = idleMs.toInt()
        if (response.status == SWITCHING) {
            if (!upgrade) {
                body.cancel()
                refuse(slot.preview.id, clientOut, BAD_GATEWAY, "unrequested upgrade")
                return
            }
            HttpMessage.writeHead(clientOut, statusLine(response), responseHeaders(slot, response, upgrade = true))
            activity.set(now())
            // From here the two sockets carry WebSocket frames. Either side closing, or idling too long, ends both.
            clientIn.clear()
            client.soTimeout = idleMs.toInt()
            val down = launch { pipe(upIn, clientOut, activity, idleMs) }
            pipe(clientIn, upOut, activity, idleMs)
            client.closeQuietly()
            upstream.closeQuietly()
            down.join()
            return
        }
        HttpMessage.writeHead(clientOut, statusLine(response), responseHeaders(slot, response, upgrade = false))
        val responseFraming = HttpBody.responseFraming(head.method, response)
        quietly { HttpBody.copy(responseFraming, upIn, clientOut) { activity.set(now()) } }
        body.cancel()
    }

    /** Copies until either end closes, ending when neither side sent a byte for [idleMs]. */
    private fun pipe(
        input: InputStream,
        output: OutputStream,
        activity: AtomicLong,
        idleMs: Long,
    ) {
        val buffer = ByteArray(PIPE_BUFFER)
        try {
            while (true) {
                val read = readActive(input, buffer, activity, idleMs)
                if (read == -1) return
                output.write(buffer, 0, read)
                output.flush()
                activity.set(now())
            }
        } catch (_: IOException) {
            // One side closed. The caller closes the other.
        } finally {
            input.closeQuietly()
            output.closeQuietly()
        }
    }

    /** One read, waiting through read timeouts while the other direction is busy. -1 at the end or when idle. */
    private fun readActive(
        input: InputStream,
        buffer: ByteArray,
        activity: AtomicLong,
        idleMs: Long,
    ): Int {
        while (true) {
            try {
                return input.read(buffer)
            } catch (_: SocketTimeoutException) {
                if (now() - activity.get() >= idleMs) return -1
            }
        }
    }

    private fun requestHeaders(
        slot: Served,
        head: RequestHead,
        upgrade: Boolean,
    ): List<Header> {
        val named = connectionTokens(head.headers)
        val devHost = "localhost:${slot.preview.port}"
        val kept =
            head.headers.mapNotNull { header ->
                val name = header.name.lowercase()
                when {
                    name == "host" -> null
                    name in HOP_BY_HOP || name in named || name == "expect" -> null
                    name.startsWith("tailscale-") || name.startsWith("x-forwarded-") || name == "forwarded" -> null
                    name == "cookie" -> withoutPreviewCookies(header.value)?.let { Header(header.name, it) }
                    name == "origin" -> Header(header.name, "http://$devHost")
                    else -> header
                }
            }
        val connection =
            if (upgrade) {
                listOf(Header("Connection", "Upgrade"), Header("Upgrade", "websocket"))
            } else {
                listOf(Header("Connection", "close"))
            }
        return listOf(Header("Host", devHost)) + kept + connection
    }

    private fun responseHeaders(
        slot: Served,
        response: ResponseHead,
        upgrade: Boolean,
    ): List<Header> {
        val named = connectionTokens(response.headers)
        val kept =
            response.headers.mapNotNull { header ->
                val name = header.name.lowercase()
                when {
                    name in HOP_BY_HOP || name in named -> null
                    name == "location" -> Header(header.name, rewriteLocation(slot, header.value))
                    name == "set-cookie" -> cleanSetCookie(header.value)?.let { Header(header.name, it) }
                    else -> header
                }
            }
        val connection =
            if (upgrade) {
                listOf(Header("Connection", "Upgrade"), Header("Upgrade", "websocket"))
            } else {
                listOf(Header("Connection", "close"))
            }
        return kept + connection
    }

    private fun rewriteLocation(
        slot: Served,
        location: String,
    ): String {
        val port = slot.preview.port
        val match =
            Regex("^(https?:)?//(localhost|127\\.0\\.0\\.1|\\[::1]):$port(?=[/?#]|$)", RegexOption.IGNORE_CASE)
                .find(location) ?: return location
        return slot.preview.origin + location.substring(match.range.last + 1)
    }

    /** Answers [status] and logs one line naming [what], a preview id or a slot. [body] false sends none. */
    private fun refuse(
        what: String,
        output: OutputStream,
        status: Int,
        reason: String,
        body: Boolean = true,
    ) {
        val text = REASONS[status] ?: "Refused"
        val bytes = if (body) "$status $text\n".toByteArray(Charsets.ISO_8859_1) else ByteArray(0)
        try {
            HttpMessage.writeHead(
                output,
                "HTTP/1.1 $status $text",
                listOf(
                    Header("Content-Type", "text/plain; charset=utf-8"),
                    Header("Content-Length", bytes.size.toString()),
                    Header("Cache-Control", "no-store"),
                    Header("Connection", "close"),
                ),
            )
            output.write(bytes)
            output.flush()
        } catch (_: IOException) {
            // The client is gone. The refusal still counts.
        }
        log("Preview request refused: $what status=$status reason=$reason")
    }

    companion object {
        private val logger = LoggerFactory.getLogger(PreviewProxy::class.java)

        /** The prefix of the cookie name. The public port follows, so two previews never share a cookie. */
        const val COOKIE_PREFIX = "__Host-rafiq_pv_"

        /** Where a ticket is exchanged for the cookie. */
        const val ENTER_PATH = "/__rafiq/enter"

        /** The paths the proxy answers itself and never forwards. A preview never opens at one. */
        const val RESERVED_PREFIX = "/__rafiq/"

        /** The kind a forwarded connection is registered as in the connection registry. */
        const val CONNECTION_KIND = "preview"

        private const val RAFIQ_COOKIE_PREFIX = "__Host-rafiq_"
        private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private val ALLOWED_SITES = setOf("same-origin", "none")
        private val FRAMING = setOf("content-length", "transfer-encoding", "host")
        private val HOP_BY_HOP =
            setOf(
                "connection",
                "keep-alive",
                "proxy-connection",
                "proxy-authenticate",
                "proxy-authorization",
                "te",
                "trailer",
                "upgrade",
            )
        private const val BACKLOG = 64
        private val ACCEPT_RETRY = 100.milliseconds
        private const val ACCEPT_WARNING_INTERVAL_MS = 60_000L
        private const val MINUTE_MS = 60_000L

        /** Refused ticket swaps audited per minute at most. */
        const val MAX_REFUSAL_AUDITS = 30

        /** The device in the audit line of a ticket that names none. */
        private const val UNKNOWN_DEVICE = "unknown"
        private const val PIPE_BUFFER = 16 * 1024
        private const val MAX_RESPONSE_HEAD = 64 * 1024
        private const val BAD_REQUEST = 400
        private const val FORBIDDEN = 403
        private const val REQUEST_TIMEOUT = 408
        private const val NOT_FOUND = 404
        private const val MISDIRECTED = 421
        private const val BAD_GATEWAY = 502
        private const val UNAVAILABLE = 503
        private const val GATEWAY_TIMEOUT = 504
        private const val SWITCHING = 101
        private val INFORMATIONAL = 100..199
        private val REASONS =
            mapOf(
                BAD_REQUEST to "Bad Request",
                FORBIDDEN to "Forbidden",
                REQUEST_TIMEOUT to "Request Timeout",
                NOT_FOUND to "Not Found",
                MISDIRECTED to "Misdirected Request",
                431 to "Request Header Fields Too Large",
                BAD_GATEWAY to "Bad Gateway",
                UNAVAILABLE to "Service Unavailable",
                GATEWAY_TIMEOUT to "Gateway Timeout",
            )

        private fun statusLine(response: ResponseHead): String =
            "HTTP/1.1 ${response.status} ${response.reason}".trimEnd()

        /** The values of the request's preview cookies named [name]. */
        internal fun cookies(
            head: RequestHead,
            name: String,
        ): List<String> =
            head
                .all("Cookie")
                .flatMap { it.split(';') }
                .map(String::trim)
                .filter { it.substringBefore('=') == name }
                .map { it.substringAfter('=') }

        /** The cookie header without any `__Host-rafiq_pv_*` cookie, or null when nothing is left. */
        internal fun withoutPreviewCookies(value: String): String? =
            value
                .split(';')
                .map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith(COOKIE_PREFIX, ignoreCase = true) }
                .joinToString("; ")
                .ifEmpty { null }

        /** A dev server's `Set-Cookie`, without a `Domain`, or null when it names one of Rafiq's cookies. */
        internal fun cleanSetCookie(value: String): String? {
            val parts = value.split(';').map(String::trim)
            if (parts
                    .first()
                    .substringBefore('=')
                    .trim()
                    .startsWith(RAFIQ_COOKIE_PREFIX, ignoreCase = true)
            ) {
                return null
            }
            return parts
                .filterNot {
                    it
                        .substringBefore(
                            '=',
                        ).trim()
                        .equals("domain", ignoreCase = true)
                }.joinToString("; ")
        }

        private fun isWebSocketUpgrade(head: RequestHead): Boolean =
            head.method == "GET" &&
                head.all("Upgrade").singleOrNull()?.equals("websocket", ignoreCase = true) == true &&
                connectionTokens(head.headers).contains("upgrade")

        private fun connectionTokens(headers: List<Header>): Set<String> =
            headers
                .filter { it.name.equals("Connection", ignoreCase = true) }
                .flatMap { it.value.split(',') }
                .map { it.trim().lowercase() }
                // Framing headers stay whatever Connection names: the body is forwarded by them.
                .filter { it.isNotEmpty() && it !in FRAMING }
                .toSet()

        private inline fun quietly(block: () -> Unit) {
            try {
                block()
            } catch (_: IOException) {
                // A side closed or cut a body short. The exchange ends with the connection.
            }
        }

        private fun Closeable.closeQuietly() {
            try {
                close()
            } catch (_: IOException) {
                // Already closed.
            }
        }
    }
}
