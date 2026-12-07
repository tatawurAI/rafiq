package ai.tatawur.rafiq.bridge.auth

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The relay's one request, against real sockets on loopback: what it sends, what it reads, when it gives up, and
 * that a second listener on another port is never touched.
 */
@Timeout(30)
class LoopbackRelayTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val tool = FakeTool(loopback)
    private val bystander = FakeTool(loopback)
    private val relay = LoopbackRelay(connectTimeout = 500.milliseconds, exchangeTimeout = 600.milliseconds)

    @AfterEach
    fun close() {
        tool.close()
        bystander.close()
    }

    private fun target(port: Int = tool.port) =
        RelayTarget(loopback, port, "localhost:$port", CallbackRequest("/callback?code=c-abc&state=st-123"))

    @Test
    fun it_sends_one_get_with_only_the_four_headers_and_returns_the_status() {
        tool.answer("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")

        val result = runBlocking { relay.send(target()) }

        assertEquals(LoopbackRelay.Result.Answered(200), result)
        assertEquals(
            listOf(
                "GET /callback?code=c-abc&state=st-123 HTTP/1.1",
                "Host: localhost:${tool.port}",
                "User-Agent: rafiq-bridge",
                "Accept: */*",
                "Connection: close",
            ),
            tool.requests.single(),
        )
        assertFalse(bystander.wasContacted(), "a listener on another port is never touched")
    }

    @Test
    fun a_redirect_from_the_tool_is_a_result_and_is_not_followed() {
        // 16
        tool.answer("HTTP/1.1 302 Found\r\nLocation: http://localhost:${bystander.port}/admin\r\n\r\n")

        val result = runBlocking { relay.send(target()) }

        assertEquals(LoopbackRelay.Result.Answered(302), result)
        assertFalse(bystander.wasContacted())
    }

    @Test
    fun a_huge_body_is_not_read() {
        // 17 and 18: only the status line is read, so a body full of secrets goes nowhere.
        tool.answer("HTTP/1.1 200 OK\r\nSet-Cookie: session=tool-secret\r\n\r\n" + "x".repeat(4 * 1024 * 1024))

        val result = runBlocking { relay.send(target()) }

        assertEquals(LoopbackRelay.Result.Answered(200), result)
        assertTrue("tool-secret" !in result.toString())
    }

    @Test
    fun a_tool_that_never_answers_or_trickles_is_given_up_on_at_the_deadline() {
        // 17
        tool.answer(null)
        assertEquals(LoopbackRelay.Result.NoAnswer, runBlocking { relay.send(target()) })

        val trickle = FakeTool(loopback).apply { trickle("HTTP/1.1 200 OK\r\n", everyMs = 150) }
        try {
            assertEquals(LoopbackRelay.Result.NoAnswer, runBlocking { relay.send(target(trickle.port)) })
        } finally {
            trickle.close()
        }
    }

    @Test
    fun an_answer_that_is_not_http_is_no_answer() {
        tool.answer("SSH-2.0-OpenSSH_9.0\r\n")

        assertEquals(LoopbackRelay.Result.NoAnswer, runBlocking { relay.send(target()) })
    }

    @Test
    fun an_interim_1xx_status_is_no_answer() {
        // A 100 Continue says nothing about whether the tool took the code, so it must not read as delivered.
        tool.answer("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\n\r\n")

        assertEquals(LoopbackRelay.Result.NoAnswer, runBlocking { relay.send(target()) })
    }

    @Test
    fun a_port_with_no_listener_is_not_connected() {
        val closed = ServerSocket(0, 1, loopback).use { it.localPort }

        assertEquals(LoopbackRelay.Result.NotConnected, runBlocking { relay.send(target(closed)) })
    }

    @Test
    fun jvm_proxy_settings_do_not_apply() {
        // 19: every proxy points at the bystander. The request must still go straight to the tool.
        val names =
            listOf(
                "http.proxyHost",
                "http.proxyPort",
                "socksProxyHost",
                "socksProxyPort",
                "http.nonProxyHosts",
                "socksNonProxyHosts",
            )
        val saved = names.associateWith { System.getProperty(it) }
        try {
            System.setProperty("http.proxyHost", "127.0.0.1")
            System.setProperty("http.proxyPort", bystander.port.toString())
            System.setProperty("socksProxyHost", "127.0.0.1")
            System.setProperty("socksProxyPort", bystander.port.toString())
            // Without these the JVM skips its proxy for loopback anyway, which would hide a missing NO_PROXY.
            System.setProperty("http.nonProxyHosts", "")
            System.setProperty("socksNonProxyHosts", "")
            tool.answer("HTTP/1.1 204 No Content\r\n\r\n")

            assertEquals(LoopbackRelay.Result.Answered(204), runBlocking { relay.send(target()) })
            assertEquals(1, tool.requests.size)
            assertFalse(bystander.wasContacted())
        } finally {
            saved.forEach { (name, value) ->
                if (value ==
                    null
                ) {
                    System.clearProperty(name)
                } else {
                    System.setProperty(name, value)
                }
            }
        }
    }

    @Test
    fun a_target_never_prints_its_request() {
        assertFalse("c-abc" in target().toString())
    }
}

/** A tool waiting on a loopback port, as a sign-in command would. It records what each connection sent. */
internal class FakeTool(
    address: InetAddress,
) : AutoCloseable {
    private val server = ServerSocket(0, BACKLOG, address)
    val port: Int = server.localPort

    /** Each connection's request line and headers, in order. */
    val requests = java.util.concurrent.CopyOnWriteArrayList<List<String>>()

    /** Accepts connections and answers each with [response], or holds them silent when it is null. */
    fun answer(response: String?) {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket =
                    try {
                        server.accept()
                    } catch (_: java.io.IOException) {
                        return@thread
                    }
                thread(isDaemon = true) {
                    socket.use {
                        requests += readHead(it.getInputStream())
                        if (response == null) {
                            Thread.sleep(SILENT_MS)
                        } else {
                            runCatching { it.getOutputStream().write(response.toByteArray()) }
                        }
                    }
                }
            }
        }
    }

    /** Sends [response] one byte at a time, [everyMs] apart. */
    fun trickle(
        response: String,
        everyMs: Long,
    ) {
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    readHead(socket.getInputStream())
                    for (byte in response.toByteArray()) {
                        socket.getOutputStream().apply {
                            write(byte.toInt())
                            flush()
                        }
                        Thread.sleep(everyMs)
                    }
                }
            }
        }
    }

    /** True when anything connected to this port within a short wait. */
    fun wasContacted(): Boolean {
        if (requests.isNotEmpty()) return true
        server.soTimeout = PROBE_MS
        return try {
            server.accept().close()
            true
        } catch (_: SocketTimeoutException) {
            false
        }
    }

    private fun readHead(input: java.io.InputStream): List<String> {
        val reader = input.bufferedReader(Charsets.US_ASCII)
        return generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
    }

    override fun close() = server.close()

    private companion object {
        const val BACKLOG = 50
        const val SILENT_MS = 5_000L
        const val PROBE_MS = 200
    }
}
