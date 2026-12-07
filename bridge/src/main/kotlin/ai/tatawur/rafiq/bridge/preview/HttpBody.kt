package ai.tatawur.rafiq.bridge.preview

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Body framing for the preview proxy. A body is copied exactly as its framing says and no further, so bytes after it
 * on the same connection are never read as part of it. Anything ambiguous, such as both `Content-Length` and
 * `Transfer-Encoding`, is refused.
 */
internal object HttpBody {
    private const val CR = '\r'.code
    private const val LF = '\n'.code
    private const val HTAB = '\t'
    private const val MAX_LINE = 8 * 1024

    /** What ends a line: CR, a bare LF, or the end of the stream. */
    private val LINE_ENDS = setOf(-1, CR, LF)
    private const val BUFFER = 16 * 1024
    private const val HEX = 16
    private const val MAX_DECIMAL_DIGITS = 18
    private const val MAX_HEX_DIGITS = 15
    private const val BAD_REQUEST = 400
    private const val BAD_GATEWAY = 502
    private const val NO_CONTENT = 204
    private const val NOT_MODIFIED = 304
    private const val FIRST_FINAL_STATUS = 200

    /** How a message body is delimited. */
    sealed interface Framing {
        data object None : Framing

        data class Fixed(
            val length: Long,
        ) : Framing

        data object Chunked : Framing

        /** Until the sender closes. Only for responses. */
        data object UntilClose : Framing
    }

    /**
     * The framing of a request body, or a [BadMessage] 400 when it is ambiguous: both headers, more than one
     * length, a transfer coding other than `chunked`, or a length that is not a plain number.
     */
    fun requestFraming(head: RequestHead): Framing {
        val encodings = head.all("Transfer-Encoding")
        val lengths = head.all("Content-Length")
        return when {
            encodings.isNotEmpty() && lengths.isNotEmpty() -> throw BadMessage(BAD_REQUEST, "ambiguous framing")
            encodings.isEmpty() && lengths.isEmpty() -> Framing.None
            lengths.isNotEmpty() -> Framing.Fixed(length(lengths, BAD_REQUEST))
            encodings.singleOrNull()?.equals("chunked", ignoreCase = true) == true -> Framing.Chunked
            else -> throw BadMessage(BAD_REQUEST, "unsupported transfer coding")
        }
    }

    /** The framing of a response body to a [method] request. */
    fun responseFraming(
        method: String,
        head: ResponseHead,
    ): Framing {
        val encodings = head.all("Transfer-Encoding")
        val lengths = head.all("Content-Length")
        val bodiless =
            method == "HEAD" || head.status < FIRST_FINAL_STATUS || head.status == NO_CONTENT ||
                head.status == NOT_MODIFIED
        return when {
            bodiless -> {
                Framing.None
            }

            encodings.isNotEmpty() && lengths.isNotEmpty() -> {
                throw BadMessage(BAD_GATEWAY, "ambiguous framing")
            }

            encodings.isNotEmpty() -> {
                if (encodings
                        .last()
                        .split(',')
                        .last()
                        .trim()
                        .equals("chunked", ignoreCase = true)
                ) {
                    Framing.Chunked
                } else {
                    Framing.UntilClose
                }
            }

            lengths.isNotEmpty() -> {
                Framing.Fixed(length(lengths, BAD_GATEWAY))
            }

            else -> {
                Framing.UntilClose
            }
        }
    }

    private fun length(
        values: List<String>,
        status: Int,
    ): Long {
        val value =
            values.singleOrNull()?.takeIf {
                it.isNotEmpty() && it.length <= MAX_DECIMAL_DIGITS &&
                    it.all(
                        Char::isDigit,
                    )
            }
        return value?.toLong() ?: throw BadMessage(status, "malformed length")
    }

    /**
     * Copies one body delimited by [framing] from [input] to [output], flushing as it goes so streams stream.
     * For [Framing.Chunked] the chunk lines are checked and copied as they are, trailers included, unless
     * [plainChunks] is set: then each size goes out as bare hex without extensions, and trailers are read and dropped,
     * so the dev server sees nothing a lenient parser could read differently from this one.
     *
     * @param onData runs after each piece is written, to note activity.
     * @throws IOException when the body is cut short or a chunk line is malformed.
     */
    fun copy(
        framing: Framing,
        input: InputStream,
        output: OutputStream,
        plainChunks: Boolean = false,
        onData: () -> Unit = {},
    ) {
        when (framing) {
            Framing.None -> Unit
            is Framing.Fixed -> copyFixed(input, output, framing.length, onData)
            Framing.Chunked -> copyChunked(input, output, plainChunks, onData)
            Framing.UntilClose -> copyToEnd(input, output, onData)
        }
        output.flush()
    }

    /** Copies everything until [input] ends. */
    fun copyToEnd(
        input: InputStream,
        output: OutputStream,
        onData: () -> Unit = {},
    ) {
        val buffer = ByteArray(BUFFER)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) return
            output.write(buffer, 0, read)
            output.flush()
            onData()
        }
    }

    private fun copyFixed(
        input: InputStream,
        output: OutputStream,
        length: Long,
        onData: () -> Unit,
    ) {
        val buffer = ByteArray(BUFFER)
        var left = length
        while (left > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read == -1) throw IOException("body cut short")
            output.write(buffer, 0, read)
            output.flush()
            onData()
            left -= read
        }
    }

    private fun copyChunked(
        input: InputStream,
        output: OutputStream,
        plain: Boolean,
        onData: () -> Unit,
    ) {
        while (true) {
            val sizeLine = readLine(input)
            val size =
                sizeLine
                    .substringBefore(';')
                    .trim(' ', HTAB)
                    .takeIf {
                        it.isNotEmpty() && it.length <= MAX_HEX_DIGITS &&
                            it.all { c -> Character.digit(c, HEX) >= 0 }
                    }?.toLong(HEX) ?: throw IOException("malformed chunk size")
            writeLine(output, if (plain) size.toString(HEX) else sizeLine)
            if (size == 0L) {
                copyTrailers(input, if (plain) null else output)
                // Dropped trailers still leave the empty line that ends the body.
                if (plain) writeLine(output, "")
                return
            }
            copyFixed(input, output, size, onData)
            if (readLine(input).isNotEmpty()) throw IOException("malformed chunk end")
            writeLine(output, "")
        }
    }

    /** Trailers, then the empty line that ends a chunked body. A null [output] reads them and drops them. */
    private fun copyTrailers(
        input: InputStream,
        output: OutputStream?,
    ) {
        do {
            val trailer = readLine(input)
            output?.let { writeLine(it, trailer) }
        } while (trailer.isNotEmpty())
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        var byte = input.read()
        while (byte !in LINE_ENDS && line.length <= MAX_LINE) {
            line.append(byte.toChar())
            byte = input.read()
        }
        if (byte != CR || input.read() != LF) throw IOException("malformed line in a body")
        return line.toString()
    }

    private fun writeLine(
        output: OutputStream,
        line: String,
    ) {
        output.write((line + "\r\n").toByteArray(Charsets.ISO_8859_1))
    }
}
