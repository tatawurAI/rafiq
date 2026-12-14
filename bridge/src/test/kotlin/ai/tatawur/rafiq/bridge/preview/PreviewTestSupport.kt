package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.FakeSessionPorts
import ai.tatawur.rafiq.bridge.server.DeviceFixture
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.bridge.server.TailscaleIdentityCheck
import ai.tatawur.rafiq.protocol.EventPayload
import ai.tatawur.rafiq.protocol.protocolJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds

val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
const val PREVIEW_HOST = "server.example.ts.net"

/** A port nothing listens on right now, for a slot's local port. */
fun freePort(): Int = ServerSocket(0, 1, LOOPBACK).use { it.localPort }

/**
 * A dev server for proxy tests, on a real loopback port. It records the head of every request it gets, so a test
 * can prove a refused request never reached it, and answers by path:
 *
 * - `/redirect` and `/away`: a 302 to the dev server's own `/login`, and to another site.
 * - `/relative`: a 302 to the dev server's own `/login`, protocol-relative.
 * - `/cookies`: one cookie named like Rafiq's and one with a `Domain`.
 * - `/ws`: a WebSocket handshake, then every byte it gets comes back.
 * - `/upload`: reads the body and answers with it as it arrived, chunk lines included.
 * - anything else: 200 `hello`.
 */
class FakeDevServer : AutoCloseable {
    private val server = ServerSocket(0, 50, LOOPBACK)
    val port: Int = server.localPort
    val requests = CopyOnWriteArrayList<RequestHead>()

    init {
        thread(isDaemon = true, name = "fake-dev-server") {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { socket.use(::serve) }
            }
        }
    }

    private fun serve(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        // Reads every request on the connection, so a smuggled second request would show up here.
        while (true) {
            val head = runCatching { HttpMessage.readRequest(input, 64 * 1024) }.getOrNull() ?: return
            requests += head
            when (head.path) {
                "/redirect" -> {
                    answer(output, "302 Found", listOf("Location: http://localhost:$port/login"))
                }

                "/relative" -> {
                    answer(output, "302 Found", listOf("Location: //127.0.0.1:$port/login"))
                }

                "/away" -> {
                    answer(output, "302 Found", listOf("Location: https://example.test/"))
                }

                "/cookies" -> {
                    answer(
                        output,
                        "200 OK",
                        listOf(
                            "Set-Cookie: __Host-rafiq_pv_8443=x; Path=/",
                            "Set-Cookie: theme=dark; Domain=.ts.net; Path=/",
                        ),
                    )
                }

                "/ws" -> {
                    output.write(
                        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
                            .toByteArray(),
                    )
                    output.flush()
                    HttpBody.copyToEnd(input, output)
                    return
                }

                "/upload" -> {
                    val body = ByteArrayOutputStream()
                    HttpBody.copy(HttpBody.requestFraming(head), input, body)
                    answer(output, "200 OK", emptyList(), body.toString(Charsets.ISO_8859_1))
                }

                else -> {
                    answer(output, "200 OK", emptyList())
                }
            }
        }
    }

    private fun answer(
        output: java.io.OutputStream,
        status: String,
        headers: List<String>,
        body: String = "hello",
    ) {
        val text = (listOf("HTTP/1.1 $status") + headers + "Content-Length: ${body.length}").joinToString("\r\n")
        output.write("$text\r\n\r\n$body".toByteArray())
        output.flush()
    }

    override fun close() = server.close()
}

/** A response as the proxy sent it. */
class Reply(
    val status: Int,
    val headers: List<Header>,
    val body: String,
) {
    fun header(name: String): List<String> = headers.filter { it.name.equals(name, ignoreCase = true) }.map { it.value }
}

/** Sends [raw] to the proxy on [port] and reads the whole answer, which ends when the proxy closes. */
fun exchange(
    port: Int,
    raw: String,
): Reply =
    Socket(LOOPBACK, port).use { socket ->
        socket.soTimeout = 10_000
        socket.getOutputStream().write(raw.toByteArray(Charsets.ISO_8859_1))
        socket.getOutputStream().flush()
        readReply(BufferedInputStream(socket.getInputStream()))
    }

fun readReply(input: InputStream): Reply {
    val head = HttpMessage.readResponse(input, 64 * 1024)
    val body = ByteArrayOutputStream()
    HttpBody.copy(HttpBody.Framing.UntilClose, input, body)
    return Reply(head.status, head.headers, body.toString(Charsets.ISO_8859_1))
}

/** A request head as the preview browser would send it, with [headers] added or overriding. */
fun browserRequest(
    path: String,
    publicPort: Int = 8443,
    cookie: String? = null,
    headers: List<Pair<String, String?>> = emptyList(),
): String {
    val base =
        linkedMapOf<String, String?>(
            "Host" to "$PREVIEW_HOST:$publicPort",
            "Sec-Fetch-Site" to "same-origin",
            "Cookie" to cookie,
        )
    headers.forEach { (name, value) -> base[name] = value }
    val lines = base.entries.filter { it.value != null }.map { "${it.key}: ${it.value}" }
    return (listOf("GET $path HTTP/1.1") + lines).joinToString("\r\n") + "\r\n\r\n"
}

/**
 * Previews over a [FakeSessionPorts] and a real device store, with every log line, audit line and event kept so a
 * test can search them. Session `ses_a` owns [dev]'s port.
 */
class PreviewRig(
    slotCount: Int = 2,
    login: String? = null,
    limits: ProxyLimits = ProxyLimits(recheckEvery = 0.milliseconds),
) : AutoCloseable {
    val dev = FakeDevServer()
    val devices = DeviceFixture()
    val ports = FakeSessionPorts()
    val slots = (0 until slotCount).map { PreviewSlot(8443 + it, freePort()) }
    val logs = CopyOnWriteArrayList<String>()
    val events = CopyOnWriteArrayList<Pair<String, EventPayload>>()
    var nowMs = 1_000_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val previews =
        Previews(
            settings = PreviewSettings(slots, PREVIEW_HOST),
            ports = ports,
            append = { session, payload -> events += session to payload },
            deviceActive = { id -> devices.service.devices().any { it.id == id && it.revokedAtMs == null } },
            connections = devices.registry,
            audit = LoggingAuditLog(logs::add),
            identity = login?.let(::TailscaleIdentityCheck),
            scope = scope,
            limits = limits,
            now = { nowMs },
            log = logs::add,
        )
    val deviceId: String
    val deviceToken: String

    init {
        val (id, token) = runBlocking { devices.pair() }
        deviceId = id
        deviceToken = token
    }

    /** Session `ses_a` listens on the dev server's port, the watcher sees it, and the phone asks for a preview. */
    fun openPreview(
        session: String = "ses_a",
        port: Int = dev.port,
    ): Preview =
        runBlocking {
            ports.listen(session, port)
            previews.watcher.update(session, ports.ports(session))
            (previews.request(session, port) as PortRequest.Opened).preview
        }

    /** A ticket URL's path and query, for [preview]. */
    fun ticketPath(
        preview: Preview,
        device: String = deviceId,
    ): String {
        val opened = previews.open(preview.id, device) as OpenResult.Opened
        return opened.response.url.removePrefix(preview.origin)
    }

    /** Enters [preview] with a fresh ticket and returns the cookie header value the browser would send. */
    fun enter(
        preview: Preview,
        vararg extra: Pair<String, String?>,
    ): String {
        val headers = listOf("Sec-Fetch-Site" to "none") + extra
        val reply =
            exchange(
                preview.slot.localPort,
                browserRequest(ticketPath(preview), preview.slot.publicPort, null, headers),
            )
        check(reply.status == 303) { "enter answered ${reply.status}" }
        return reply.header("Set-Cookie").single().substringBefore(';')
    }

    /** Everything a person could read afterwards: log lines, audit lines and the events as stored. */
    fun everythingWritten(): String =
        (logs + events.map { protocolJson.encodeToString(EventPayload.serializer(), it.second) }).joinToString("\n")

    override fun close() {
        runBlocking { previews.stop() }
        scope.cancel()
        dev.close()
        devices.close()
    }
}
