package ai.tatawur.rafiq.bridge.preview

import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.time.Duration

/**
 * A client connection's input with an absolute deadline. A read timeout alone restarts with every byte, so a client
 * that sends one byte just before each timeout could hold a connection forever. Before each read this sets the
 * socket's timeout to whatever is left until the deadline, so the whole phase (the head, or the body) ends on time
 * however the bytes trickle in.
 *
 * With no deadline set, reads leave the socket's timeout alone: an idle-timed WebSocket sets its own.
 *
 * @param nanos a monotonic clock in nanoseconds.
 */
internal class DeadlineInput(
    private val socket: Socket,
    private val input: InputStream,
    private val nanos: () -> Long = System::nanoTime,
) : InputStream() {
    @Volatile private var deadlineNanos: Long? = null

    /** Every read from now on must finish within [budget] of this call. */
    fun within(budget: Duration) {
        deadlineNanos = nanos() + budget.inWholeNanoseconds
    }

    /** No deadline: reads keep whatever timeout the socket has. */
    fun clear() {
        deadlineNanos = null
    }

    override fun read(): Int {
        arm()
        return input.read()
    }

    override fun read(
        b: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        arm()
        return input.read(b, off, len)
    }

    override fun available(): Int = input.available()

    override fun close() = input.close()

    /** Sets the socket timeout to the time left, or fails at once when none is. */
    private fun arm() {
        val deadline = deadlineNanos ?: return
        val leftMs = (deadline - nanos()) / NANOS_PER_MS
        if (leftMs <= 0) throw SocketTimeoutException("deadline passed")
        socket.soTimeout = leftMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
