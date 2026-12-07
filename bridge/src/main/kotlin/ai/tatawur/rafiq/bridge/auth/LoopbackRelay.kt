package ai.tatawur.rafiq.bridge.auth

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Sends the one request of a sign-in relay: a `GET` of the caught redirect to the tool waiting on a loopback port
 * of your server (ADR 0015, "What the bridge requests").
 *
 * - It connects to [RelayTarget.address], a literal from `SessionPorts`, with a plain socket built with
 *   [Proxy.NO_PROXY]. No name is resolved, and no JVM proxy setting applies.
 * - It sends `Host`, `User-Agent: rafiq-bridge`, an `Accept` of any type and `Connection: close`, and nothing else.
 * - It reads the first status line and stops. An interim `1xx` status is no answer. No header and no body is
 *   read, so a redirect is never followed and the tool's answer cannot reach your phone.
 * - Connecting may take [connectTimeout], and the whole exchange [exchangeTimeout].
 *
 * @param ioDispatcher runs the blocking socket. Tests can pass their own.
 */
class LoopbackRelay(
    private val connectTimeout: Duration = 3.seconds,
    private val exchangeTimeout: Duration = 10.seconds,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /** How a relay ended. */
    sealed interface Result {
        /** The tool answered with [status]. The request was sent, so the flow is spent. */
        data class Answered(
            val status: Int,
        ) : Result

        /** Nothing was sent: the connection was refused or did not open in time. */
        data object NotConnected : Result

        /** The request was sent, but no final status line came back in time, or it was not HTTP or was 1xx. */
        data object NoAnswer : Result
    }

    /** Sends [target]'s request and returns how it ended. Never throws for a network failure. */
    suspend fun send(target: RelayTarget): Result =
        withContext(ioDispatcher) {
            val started = TimeSource.Monotonic.markNow()
            Socket(Proxy.NO_PROXY).use { socket ->
                try {
                    socket.connect(InetSocketAddress(target.address, target.port), connectTimeout.millis())
                } catch (_: IOException) {
                    return@withContext Result.NotConnected
                }
                try {
                    socket.getOutputStream().apply {
                        write(target.requestBytes())
                        flush()
                    }
                    val line =
                        readStatusLine(socket, socket.getInputStream()) { exchangeTimeout - started.elapsedNow() }
                    line?.let(::statusOf)?.let { Result.Answered(it) } ?: Result.NoAnswer
                } catch (_: IOException) {
                    Result.NoAnswer
                }
            }
        }

    /**
     * The first line of the answer, or null when it does not end within [MAX_STATUS_LINE] bytes or before the
     * deadline. Each read waits only for the time left, so a tool that trickles bytes still ends at the deadline.
     */
    private fun readStatusLine(
        socket: Socket,
        input: InputStream,
        left: () -> Duration,
    ): String? {
        val line = StringBuilder()
        var status: String? = null
        var reading = true
        while (reading && line.length < MAX_STATUS_LINE) {
            when (val byte = readByte(socket, input, left())) {
                -1 -> {
                    reading = false
                }

                '\n'.code -> {
                    status = line.toString().removeSuffix("\r")
                    reading = false
                }

                else -> {
                    line.append(byte.toChar())
                }
            }
        }
        return status
    }

    /** One byte, or -1 at the end of the stream or when [remaining] runs out first. */
    private fun readByte(
        socket: Socket,
        input: InputStream,
        remaining: Duration,
    ): Int =
        if (remaining <= Duration.ZERO) {
            -1
        } else {
            socket.soTimeout = remaining.millis()
            try {
                input.read()
            } catch (_: SocketTimeoutException) {
                -1
            }
        }

    private fun statusOf(line: String): Int? =
        STATUS_LINE
            .matchEntire(line)
            ?.groupValues
            ?.get(1)
            ?.toInt()

    private fun Duration.millis(): Int = inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

    private companion object {
        const val MAX_STATUS_LINE = 1024

        // 1xx is not an answer: an interim status says nothing about whether the tool took the code.
        val STATUS_LINE = Regex("""HTTP/1\.[01] ([2-5][0-9][0-9])(?: .*)?""")
    }
}

/**
 * The one request a relay sends.
 *
 * @property address the loopback address to connect to, as a literal from `SessionPorts`.
 * @property hostHeader the `Host` header: the host and port the sign-in URL declared.
 * @property request the path and query, checked by [CallbackUrlPolicy.check]. It carries the authorization code.
 */
class RelayTarget(
    val address: InetAddress,
    val port: Int,
    val hostHeader: String,
    val request: CallbackRequest,
) {
    /** The request's bytes. Every part was checked to be visible ASCII, so nothing can break the request line. */
    internal fun requestBytes(): ByteArray =
        (
            "GET ${request.requestTarget} HTTP/1.1\r\n" +
                "Host: $hostHeader\r\n" +
                "User-Agent: rafiq-bridge\r\n" +
                "Accept: */*\r\n" +
                "Connection: close\r\n\r\n"
        ).toByteArray(Charsets.US_ASCII)

    // The request carries the authorization code, so it never prints.
    override fun toString(): String = "RelayTarget(port=$port)"
}
