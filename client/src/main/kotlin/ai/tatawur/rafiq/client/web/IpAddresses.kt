package ai.tatawur.rafiq.client.web

/** Reads an IPv6 address without brackets, `::` compression and a dotted IPv4 tail included, as 16 bytes. */
@Suppress("ReturnCount", "MagicNumber")
internal fun parseIpv6(text: String): ByteArray? {
    if (text.isEmpty() || text.count { it == ':' } > 7 + 1 || "%" in text) return null
    val halves = text.split("::")
    if (halves.size > 2) return null
    val head = groupsOf(halves[0]) ?: return null
    val tail = if (halves.size == 2) groupsOf(halves[1]) ?: return null else emptyList()
    val missing = 8 - head.size - tail.size
    // `::` stands for at least one zero group. Without it, all eight groups are written.
    val fits = if (halves.size == 2) missing >= 1 else missing == 0
    if (!fits) return null
    val groups = head + List(missing) { 0 } + tail
    return ByteArray(16) { i -> (groups[i / 2] shr (if (i % 2 == 0) 8 else 0) and 0xff).toByte() }
}

@Suppress("ReturnCount", "MagicNumber")
private fun groupsOf(part: String): List<Int>? {
    if (part.isEmpty()) return emptyList()
    val pieces = part.split(':')
    val last = pieces.last()
    val dotted = '.' in last
    val hex = if (dotted) pieces.dropLast(1) else pieces
    // toIntOrNull alone would take a sign, so `+1` and `-1` are refused here first.
    val groups = hex.map { piece -> piece.takeIf(::isHexGroup)?.toInt(16) ?: return null }
    if (!dotted) return groups
    val quad = last.split('.')
    if (quad.size != 4 || !quad.all(::isDecimalOctet)) return null
    val bytes = quad.map { it.toInt() }.takeIf { b -> b.all { it <= 255 } } ?: return null
    return groups + listOf((bytes[0] shl 8) or bytes[1], (bytes[2] shl 8) or bytes[3])
}

// One to four hex digits, the only spelling of an IPv6 group.
@Suppress("MagicNumber")
private fun isHexGroup(text: String): Boolean =
    text.length in 1..4 && text.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

// One to three decimal digits; the value is checked against 255 separately.
@Suppress("MagicNumber")
private fun isDecimalOctet(text: String): Boolean = text.length in 1..3 && text.all { it in '0'..'9' }

/** RFC 5952 text: lower-case hex without leading zeros, the longest run of two or more zero groups as `::`. */
@Suppress("MagicNumber")
internal fun formatIpv6(bytes: ByteArray): String {
    val groups = (0 until 8).map { ((bytes[2 * it].toInt() and 0xff) shl 8) or (bytes[2 * it + 1].toInt() and 0xff) }
    var bestStart = -1
    var bestLength = 1
    var i = 0
    while (i < 8) {
        if (groups[i] == 0) {
            var j = i
            while (j < 8 && groups[j] == 0) j++
            if (j - i > bestLength) {
                bestStart = i
                bestLength = j - i
            }
            i = j
        } else {
            i++
        }
    }
    val text = groups.map { it.toString(16) }
    if (bestStart < 0) return text.joinToString(":")
    val before = text.subList(0, bestStart).joinToString(":")
    val after = text.subList(bestStart + bestLength, 8).joinToString(":")
    return "$before::$after"
}

@Suppress("MagicNumber")
internal fun formatIpv4(value: Long): String =
    (3 downTo 0).joinToString(".") { ((value shr (8 * it)) and 0xff).toString() }

/**
 * Reads an IPv4 address the way browsers do, so `2130706433`, `0x7f.1`, `127.1` and `017700000001` are all
 * seen for what they are: one to four parts, each decimal, hex (`0x`) or octal (leading `0`), the last part
 * filling the remaining bytes. Null when [name] is not such a number.
 */
@Suppress("ReturnCount", "MagicNumber") // Byte arithmetic, one rule per line.
internal fun parseIpv4Number(name: String): Long? {
    val parts = name.removeSuffix(".").split('.')
    if (parts.isEmpty() || parts.size > 4) return null
    val values = parts.map { parseIpv4Part(it) ?: return null }
    val leading = values.dropLast(1)
    if (leading.any { it > 255 }) return null
    val last = values.last()
    val lastBytes = 4 - leading.size
    if (last >= 1L shl (8 * lastBytes)) return null
    var result = 0L
    leading.forEachIndexed { index, value -> result = result or (value shl (8 * (3 - index))) }
    return result or last
}

@Suppress("ReturnCount", "MagicNumber")
internal fun parseIpv4Part(part: String): Long? {
    if (part.isEmpty()) return null
    val (digits, radix) =
        when {
            part.startsWith("0x") || part.startsWith("0X") -> part.substring(2) to 16
            part.length > 1 && part.startsWith("0") -> part.substring(1) to 8
            else -> part to 10
        }
    if (digits.isEmpty()) return if (radix == 16) 0L else null
    // Leading zeros change nothing for a browser, so they must not push a part past the length cap.
    val significant = digits.trimStart('0').ifEmpty { "0" }
    if (significant.length > 12) return null
    return significant.toLongOrNull(radix)?.takeIf { it >= 0 }
}
