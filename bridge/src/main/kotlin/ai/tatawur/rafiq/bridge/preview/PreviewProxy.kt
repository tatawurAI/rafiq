package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.PortCheck
import ai.tatawur.rafiq.bridge.net.SessionPort
import ai.tatawur.rafiq.bridge.net.SessionPorts
import ai.tatawur.rafiq.bridge.server.AuditLog
import ai.tatawur.rafiq.bridge.server.ConnectionRegistry
import ai.tatawur.rafiq.bridge.server.TailscaleIdentityCheck
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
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
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The limits of [PreviewProxy], from ADR 0015 ("Limits"), with the ones the ADR leaves open set here.
 *
 * @property maxUpstream upstream connections open at once per preview.
 * @property maxHeadBytes the largest request head.
 * @property responseTimeout how long the dev server may take to start its answer.
 * @property idleTimeout how long a WebSocket or a streamed body may go without a byte in either direction.
 * @property headTimeout how long a client may take to send its request head.
 * @property connectTimeout how long connecting to the dev server may take.
 * @property recheckEvery how often, at most, the port's owner is checked again before a new upstream connection.
 * @property maxClients client connections open at once per preview, before any gate, so a flood is bounded.
 */
data class ProxyLimits(
    val maxUpstream: Int = MAX_UPSTREAM,
    val maxHeadBytes: Int = MAX_HEAD_BYTES,
    val responseTimeout: Duration = 60.seconds,
    val idleTimeout: Duration = 5.minutes,
    val headTimeout: Duration = 30.seconds,
    val connectTimeout: Duration = 3.seconds,
    val recheckEvery: Duration = 1.seconds,
    val maxClients: Int = MAX_CLIENTS,
) {
    private companion object {
        const val MAX_UPSTREAM = 32
        const val MAX_HEAD_BYTES = 16 * 1024
        const val MAX_CLIENTS = 128
    }
}

/**
 * The reverse proxy of each preview slot (ADR 0015, "What the proxy does with every other request").
 *
 * Each open preview gets a listener on `127.0.0.1:<local port>` of its slot, which `tailscale serve` publishes as
 * `https://<host>:<public port>`. Every request passes, in this order:
 *
 * 1. `Host` is exactly the preview's `<host>:<public port>`, or 421. This stops DNS rebinding.
 * 2. With `RAFIQ_TAILSCALE_LOGIN`, the `Tailscale-User-Login` header names that login, or 403.
 * 3. `Sec-Fetch-Site` is present, once, and is `same-origin` or `none`, or 403. Cookies do not isolate ports, so
 *    this is what keeps one preview's page, or any other site, from using a preview cookie.
 * 4. An `Origin`, when sent, is the preview's own origin, or 403.
 * 5. `/__rafiq/enter?ticket=...` swaps a ticket for the cookie `__Host-rafiq_pv_<public port>` and answers 303 to
 *    `/`, so the ticket leaves the address bar. Any other `/__rafiq/` path is 404 and never forwarded.
 * 6. Everything else needs a cookie of this preview whose device is active in the device store right now, or 403.
 *
 * Only then is the request forwarded, to the loopback address [SessionPorts.check] returned, as a literal, with no
 * DNS and no proxy, after a fresh check that the port is still the session's ([ProxyLimits.recheckEvery]). A port
 * that is not gets 502 and the preview ends through [onPortLost].
 *
 * On the way: `Host` becomes `localhost:<dev port>`, the preview's own `Origin` becomes `http://localhost:<dev
 * port>`, and the `__Host-rafiq_pv_*` cookies, every `Tailscale-*` header and hop-by-hop headers are removed. Only a
 * `websocket` upgrade is forwarded; after the dev server's 101 the two sockets are joined. Back: a `Location` on
 * the dev port of `localhost`, `127.0.0.1` or `[::1]` becomes the public origin, a `Set-Cookie` named
 * `__Host-rafiq_*` is dropped, and others lose their `Domain`. Redirects are passed on, never followed. Each
 * connection carries one request (`Connection: close`), so no second request on it can skip the gate.
 *
 * Every forwarded connection is registered under its device in [connections], so revoking the device closes it.
 * No line this class logs holds a ticket, a cookie, a request target or a header value.
 *
 * @param audit records each ticket swapped for a cookie.
 * @param deviceActive true when the device exists and is not revoked, asked of the device store on each request.
 * @param identity the Tailscale login check, or null without `RAFIQ_TAILSCALE_LOGIN`.
 * @param onPortLost ends a preview whose port is no longer the session's.
 * @param dispatcher runs the blocking socket work. Virtual threads by default.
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
    private val log: (String) -> Unit = { logger.info(it) },
) : SlotListeners {
    /** The listener of one open preview, and everything it has open. */
    private inner class Slot(
        val preview: Preview,
        val server: ServerSocket,
    ) {
        val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
        val upstream = Semaphore(limits.maxUpstream)
        val clients = Semaphore(limits.maxClients)
        val cookieName = COOKIE_PREFIX + preview.slot.publicPort
        val hostHeader = "$host:${preview.slot.publicPort}"

        @Volatile var lastCheck: Pair<Long, SessionPort>? = null

        @Volatile var job: Job? = null

        fun closeAll() {
            job?.cancel()
            server.closeQuietly()
            sockets.forEach { it.closeQuietly() }
        }
    }

    private val slots = ConcurrentHashMap<String, Slot>()

    override fun open(preview: Preview): Boolean {
        val server =
            try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(LOOPBACK, preview.slot.localPort), BACKLOG)
                }
            } catch (failure: IOException) {
                log(
                    "Preview slot ${preview.slot.publicPort}:${preview.slot.localPort} skipped, its local port " +
                        "cannot be bound: ${failure.javaClass.simpleName}",
                )
                return false
            }
        val slot = Slot(preview, server)
        slots[preview.id] = slot
        slot.job = scope.launch(dispatcher) { accept(slot) }
        return true
    }

    override fun close(preview: Preview) {
        slots.remove(preview.id)?.closeAll()
    }

    /** Closes every listener and socket, when the bridge stops. */
    fun closeAll() {
        slots.values.forEach(Slot::closeAll)
        slots.clear()
    }

    private suspend fun accept(slot: Slot) =
        coroutineScope {
            while (true) {
                val client =
                    try {
                        slot.server.accept()
                    } catch (_: IOException) {
                        return@coroutineScope
                    }
                if (!slot.clients.tryAcquire()) {
                    client.closeQuietly()
                    continue
                }
                slot.sockets += client
                launch {
                    try {
                        serve(slot, client)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: IOException) {
                        // A peer that went away or broke the protocol. Nothing to answer and nothing to log.
                    } finally {
                        slot.sockets -= client
                        client.closeQuietly()
                        slot.clients.release()
                    }
                }
            }
        }

    private suspend fun serve(
        slot: Slot,
        client: Socket,
    ) {
        client.soTimeout = limits.headTimeout.inWholeMilliseconds.toInt()
        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()
        val head =
            try {
                HttpMessage.readRequest(input, limits.maxHeadBytes) ?: return
            } catch (bad: BadMessage) {
                refuse(slot, output, bad.status, "malformed request")
                return
            }
        when (val decision = gate(slot, head, client.inetAddress)) {
            is Decision.Refuse -> refuse(slot, output, decision.status, decision.reason)
            is Decision.Enter -> enter(slot, head, output)
            is Decision.Forward -> forward(slot, head, decision.deviceId, client, input, output)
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
        slot: Slot,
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

    /** `GET /__rafiq/enter?ticket=...`: a valid ticket becomes the cookie, then 303 to `/`. */
    private suspend fun enter(
        slot: Slot,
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
        val cookie = ticket?.let { tickets.redeem(it, slot.preview.id, deviceActive) }
        if (cookie == null) {
            refuse(slot, output, FORBIDDEN, "ticket refused")
            return
        }
        HttpMessage.writeHead(
            output,
            "HTTP/1.1 303 See Other",
            listOf(
                Header("Location", "/"),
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
        slot: Slot,
        head: RequestHead,
        deviceId: String,
        client: Socket,
        input: InputStream,
        output: OutputStream,
    ) {
        val framing =
            try {
                HttpBody.requestFraming(head)
            } catch (bad: BadMessage) {
                refuse(slot, output, bad.status, "framing")
                return
            }
        val upgrade = isWebSocketUpgrade(head)
        if (upgrade && framing != HttpBody.Framing.None) {
            refuse(slot, output, BAD_REQUEST, "upgrade with a body")
            return
        }
        if (!slot.upstream.tryAcquire()) {
            refuse(slot, output, UNAVAILABLE, "too many connections")
            return
        }
        try {
            val target = recheck(slot)
            if (target == null) {
                refuse(slot, output, BAD_GATEWAY, "port no longer the session's")
                onPortLost(slot.preview.id)
                return
            }
            val upstream = connect(target)
            if (upstream == null) {
                refuse(slot, output, BAD_GATEWAY, "dev server unreachable")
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

    /** The port's current owner check, reused for [ProxyLimits.recheckEvery]. Null when it is not the session's. */
    private suspend fun recheck(slot: Slot): SessionPort? {
        val at = now()
        slot.lastCheck?.let { (checkedAt, port) ->
            if (at - checkedAt < limits.recheckEvery.inWholeMilliseconds) return port
        }
        val check = ports.check(slot.preview.sessionId, slot.preview.port)
        return (check as? PortCheck.Eligible)?.port?.also { slot.lastCheck = at to it }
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
        slot: Slot,
        head: RequestHead,
        framing: HttpBody.Framing,
        upgrade: Boolean,
        client: Socket,
        clientIn: InputStream,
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
        slot: Slot,
        head: RequestHead,
        framing: HttpBody.Framing,
        upgrade: Boolean,
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
        upstream: Socket,
    ) {
        val upIn = BufferedInputStream(upstream.getInputStream())
        val upOut = upstream.getOutputStream()
        HttpMessage.writeHead(upOut, "${head.method} ${head.target} HTTP/1.1", requestHeaders(slot, head, upgrade))
        val activity = AtomicLong(now())
        val idleMs = limits.idleTimeout.inWholeMilliseconds
        client.soTimeout = idleMs.toInt()
        // The body goes up while the answer comes down, so a server that answers early does not deadlock.
        val body = launch { quietly { HttpBody.copy(framing, clientIn, upOut) { activity.set(now()) } } }
        upstream.soTimeout = limits.responseTimeout.inWholeMilliseconds.toInt()
        var response =
            try {
                HttpMessage.readResponse(upIn, MAX_RESPONSE_HEAD)
            } catch (_: SocketTimeoutException) {
                body.cancel()
                refuse(slot, clientOut, GATEWAY_TIMEOUT, "dev server did not answer")
                return
            } catch (bad: BadMessage) {
                body.cancel()
                refuse(slot, clientOut, bad.status, "bad answer from dev server")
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
                refuse(slot, clientOut, BAD_GATEWAY, "unrequested upgrade")
                return
            }
            HttpMessage.writeHead(clientOut, statusLine(response), responseHeaders(slot, response, upgrade = true))
            activity.set(now())
            // From here the two sockets carry WebSocket frames. Either side closing, or idling too long, ends both.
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
        slot: Slot,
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
                    name.startsWith("tailscale-") -> null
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
        slot: Slot,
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
        slot: Slot,
        location: String,
    ): String {
        val port = slot.preview.port
        val match =
            Regex("^https?://(localhost|127\\.0\\.0\\.1|\\[::1]):$port(?=[/?#]|$)", RegexOption.IGNORE_CASE)
                .find(location) ?: return location
        return slot.preview.origin + location.substring(match.range.last + 1)
    }

    private suspend fun refuse(
        slot: Slot,
        output: OutputStream,
        status: Int,
        reason: String,
    ) {
        val text = REASONS[status] ?: "Refused"
        val body = "$status $text\n".toByteArray(Charsets.ISO_8859_1)
        try {
            HttpMessage.writeHead(
                output,
                "HTTP/1.1 $status $text",
                listOf(
                    Header("Content-Type", "text/plain; charset=utf-8"),
                    Header("Content-Length", body.size.toString()),
                    Header("Cache-Control", "no-store"),
                    Header("Connection", "close"),
                ),
            )
            output.write(body)
            output.flush()
        } catch (_: IOException) {
            // The client is gone. The refusal still counts.
        }
        log("Preview request refused: id=${slot.preview.id} status=$status reason=$reason")
    }

    companion object {
        private val logger = LoggerFactory.getLogger(PreviewProxy::class.java)

        /** The prefix of the cookie name. The public port follows, so two previews never share a cookie. */
        const val COOKIE_PREFIX = "__Host-rafiq_pv_"

        /** Where a ticket is exchanged for the cookie. */
        const val ENTER_PATH = "/__rafiq/enter"

        /** The kind a forwarded connection is registered as in the connection registry. */
        const val CONNECTION_KIND = "preview"

        private const val RESERVED_PREFIX = "/__rafiq/"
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
        private const val PIPE_BUFFER = 16 * 1024
        private const val MAX_RESPONSE_HEAD = 64 * 1024
        private const val BAD_REQUEST = 400
        private const val FORBIDDEN = 403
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
