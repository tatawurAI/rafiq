package ai.tatawur.rafiq.client.terminal

import java.io.ByteArrayOutputStream

/**
 * Rewrites Ctrl with a letter or `[` from the emulator's `CSI <codepoint> ; <modifier> u` form into
 * the control byte xterm sends, so Ctrl then `C` is Ctrl-C even when the keyboard sent a capital.
 *
 * The emulator writes `CSI u` for Ctrl with any character other than a lowercase letter, and for
 * Ctrl with `i`, `j` and `m`, since those control bytes are also Tab, line feed and Enter. Most
 * programs in a pane do not read `CSI u`, and a phone keyboard often sends a capital after Shift or
 * at the start of a field. xterm sends the plain control byte in all these cases.
 *
 * Only modifier 5 (Ctrl) and 7 (Ctrl and Alt) change. Ctrl and Alt become ESC and the control byte,
 * as Alt does for any other key. Every other sequence, and a sequence cut across two chunks, is
 * left as it is.
 */
fun xtermControlKeys(bytes: ByteArray): ByteArray {
    if (bytes.none { it == ESC }) return bytes
    val out = ByteArrayOutputStream(bytes.size)
    var i = 0
    while (i < bytes.size) {
        val key = if (bytes[i] == ESC) controlKeyAt(bytes, i) else null
        if (key == null) {
            out.write(bytes[i].toInt())
            i++
        } else {
            if (key.alt) out.write(ESC.toInt())
            out.write(key.control)
            i = key.end
        }
    }
    return out.toByteArray()
}

private class ControlKey(
    val control: Int,
    val alt: Boolean,
    val end: Int,
)

/** The control key encoded at [at] as `ESC [ digits ; digits u`, or null for anything else. */
private fun controlKeyAt(
    bytes: ByteArray,
    at: Int,
): ControlKey? {
    if (at + 1 >= bytes.size || bytes[at + 1] != LEFT_BRACKET) return null
    val codepoint = digitsAt(bytes, at + 2) ?: return null
    val semicolon = codepoint.end
    if (semicolon >= bytes.size || bytes[semicolon] != SEMICOLON) return null
    val modifier = digitsAt(bytes, semicolon + 1) ?: return null
    if (modifier.end >= bytes.size || bytes[modifier.end] != FINAL_U) return null
    val alt =
        when (modifier.value) {
            CTRL -> false
            CTRL_ALT -> true
            else -> return null
        }
    val c = codepoint.value
    if (c !in 'a'.code..'z'.code && c !in 'A'.code..'Z'.code && c != '['.code) return null
    return ControlKey(c and CONTROL_MASK, alt, modifier.end + 1)
}

private class Digits(
    val value: Int,
    val end: Int,
)

/** One to [MAX_DIGITS] decimal digits at [at], or null when there are none or too many. */
private fun digitsAt(
    bytes: ByteArray,
    at: Int,
): Digits? {
    var i = at
    var value = 0
    while (i < bytes.size && bytes[i] in DIGIT_0..DIGIT_9 && i - at < MAX_DIGITS) {
        value = value * DECIMAL + (bytes[i] - DIGIT_0)
        i++
    }
    if (i == at || (i < bytes.size && bytes[i] in DIGIT_0..DIGIT_9)) return null
    return Digits(value, i)
}

private const val ESC: Byte = 0x1b
private const val LEFT_BRACKET = '['.code.toByte()
private const val SEMICOLON = ';'.code.toByte()
private const val FINAL_U = 'u'.code.toByte()
private const val DIGIT_0 = '0'.code.toByte()
private const val DIGIT_9 = '9'.code.toByte()
private const val DECIMAL = 10
private const val MAX_DIGITS = 7

// The xterm modifier parameter: 1 plus the Shift (1), Alt (2) and Ctrl (4) bits.
private const val CTRL = 5
private const val CTRL_ALT = 7

// A control byte is the character's low five bits: C and c give 0x03, [ gives ESC.
private const val CONTROL_MASK = 0x1f
