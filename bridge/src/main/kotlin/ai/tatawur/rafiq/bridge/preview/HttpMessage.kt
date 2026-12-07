package ai.tatawur.rafiq.bridge.preview

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** One header as it was sent: the name keeps its case, the value has its surrounding whitespace removed. */
data class Header(
    val name: String,
    val value: String,
)

/** A message head the proxy refuses to read, with the status to answer. The message never quotes the input. */
class BadMessage(
    val status: Int,
    message: String,
) : IOException(message)

/** The head of an HTTP/1.x request: request line and headers. The target is in origin form, starting with `/`. */
class RequestHead(
    val method: String,
    val target: String,
    val headers: List<Header>,
) {
    /** Every value of [name], compared without case. */
    fun all(name: String): List<String> = headers.filter { it.name.equals(name, ignoreCase = true) }.map { it.value }

    /** The path, without the query. */
    val path: String get() = target.substringBefore('?')

    // The target and headers can hold credentials (a ticket, a cookie), so they are never printed.
    override fun toString(): String = "RequestHead(method=$method)"
}

/** The head of an HTTP/1.x response. */
class ResponseHead(
    val status: Int,
    val reason: String,
    val headers: List<Header>,
) {
    fun all(name: String): List<String> = headers.filter { it.name.equals(name, ignoreCase = true) }.map { it.value }

    override fun toString(): String = "ResponseHead(status=$status)"
}

/**
 * Strict HTTP/1.1 head parsing for the preview proxy. Strict because the proxy decides on the head and then forwards
 * bytes: anything two parsers could read differently (a bare LF, a folded header, a space before the colon) is
 * refused rather than guessed at. Bodies are [HttpBody]'s.
 */
internal object HttpMessage {
    private const val CR = '\r'.code
    private const val LF = '\n'.code
    private const val HTAB = '\t'
    private const val DEL = 0x7f
    private const val REQUEST_LINE_PARTS = 3
    private const val BAD_REQUEST = 400
    private const val HEADERS_TOO_LARGE = 431
    private const val BAD_GATEWAY = 502
    private val TOKEN = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private val TARGET = Regex("/[!-~]*")
    private val VERSION = Regex("HTTP/1\\.[01]")
    private val STATUS = Regex("[1-5][0-9][0-9]")

    /**
     * Reads a request head of at most [maxBytes]. Returns null when the connection closed before any byte.
     *
     * @throws BadMessage 431 when the head is too large, 400 when it is malformed. A header name with `_` is
     *   malformed here: servers that fold `_` into `-` would read `Transfer_Encoding` as framing the proxy never saw.
     */
    fun readRequest(
        input: InputStream,
        maxBytes: Int,
    ): RequestHead? {
        val lines = readHead(input, maxBytes, HEADERS_TOO_LARGE, BAD_REQUEST) ?: return null
        val parts = lines.first().split(' ')
        if (!isRequestLine(parts)) fail(BAD_REQUEST, "malformed request line")
        val headers = headers(lines.drop(1), BAD_REQUEST)
        if (headers.any { '_' in it.name }) fail(BAD_REQUEST, "underscore in a header name")
        return RequestHead(parts[0], parts[1], headers)
    }

    private fun isRequestLine(parts: List<String>): Boolean =
        parts.size == REQUEST_LINE_PARTS &&
            TOKEN.matches(parts[0]) &&
            TARGET.matches(parts[1]) &&
            VERSION.matches(parts[2])

    /**
     * Reads a response head of at most [maxBytes].
     *
     * @throws BadMessage 502 when it is too large, malformed, or the connection closed first.
     */
    fun readResponse(
        input: InputStream,
        maxBytes: Int,
    ): ResponseHead {
        val lines = readHead(input, maxBytes, BAD_GATEWAY, BAD_GATEWAY) ?: fail(BAD_GATEWAY, "no response")
        val statusLine = lines.first()
        val version = statusLine.substringBefore(' ')
        val code = statusLine.substringAfter(' ', "").substringBefore(' ')
        val reason = statusLine.substringAfter(' ').substringAfter(' ', "")
        if (!VERSION.matches(version) || !STATUS.matches(code) || reason.any(::isControl)) {
            fail(BAD_GATEWAY, "malformed status line")
        }
        return ResponseHead(code.toInt(), reason, headers(lines.drop(1), BAD_GATEWAY))
    }

    private fun isControl(char: Char): Boolean = (char < ' ' && char != HTAB) || char.code == DEL

    private fun headers(
        lines: List<String>,
        status: Int,
    ): List<Header> =
        lines.map { line ->
            val name = line.substringBefore(':', "")
            val value = line.substringAfter(':').trim(' ', HTAB)
            // No space before the colon and no folded continuation line: both are smuggling tools.
            if (!TOKEN.matches(name) || value.any(::isControl)) fail(status, "malformed header")
            Header(name, value)
        }

    /** The head's lines, without the empty line that ends it. Null when the stream ended before any byte. */
    private fun readHead(
        input: InputStream,
        maxBytes: Int,
        tooLarge: Int,
        malformed: Int,
    ): List<String>? {
        val lines = mutableListOf<String>()
        val budget = intArrayOf(maxBytes)
        while (true) {
            val line = readHeadLine(input, budget, tooLarge, malformed, first = lines.isEmpty()) ?: return null
            if (line.isEmpty()) return lines.ifEmpty { fail(malformed, "empty request line") }
            lines += line
        }
    }

    /** One line of a head, ending in CRLF, counted against [budget]. Null at end of stream before the first byte. */
    private fun readHeadLine(
        input: InputStream,
        budget: IntArray,
        tooLarge: Int,
        malformed: Int,
        first: Boolean,
    ): String? {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte == -1 && first && line.isEmpty()) return null
            budget[0] -= 1
            when {
                byte == -1 -> fail(malformed, "incomplete head")
                budget[0] < 0 -> fail(tooLarge, "head too large")
                byte == LF -> fail(malformed, "bare LF")
                byte == CR -> return line.toString().takeIf { input.read() == LF } ?: fail(malformed, "bare CR")
                else -> line.append(byte.toChar())
            }
        }
    }

    /** Writes a head: the first line, the headers, and the empty line. */
    fun writeHead(
        output: OutputStream,
        firstLine: String,
        headers: List<Header>,
    ) {
        val text = StringBuilder(firstLine).append("\r\n")
        headers.forEach {
            text
                .append(it.name)
                .append(": ")
                .append(it.value)
                .append("\r\n")
        }
        text.append("\r\n")
        output.write(text.toString().toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun fail(
        status: Int,
        message: String,
    ): Nothing = throw BadMessage(status, message)
}
