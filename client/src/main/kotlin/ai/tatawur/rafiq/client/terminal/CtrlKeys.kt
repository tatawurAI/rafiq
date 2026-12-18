package ai.tatawur.rafiq.client.terminal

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
    // ISO 8859-1 maps each byte to one char and back, so UTF-8 text around the keys survives untouched.
    val text = String(bytes, Charsets.ISO_8859_1)
    val rewritten =
        CTRL_KEY.replace(text) { match ->
            val codepoint = match.groupValues[1].toInt()
            val control = (codepoint and CONTROL_MASK).toChar().toString()
            if (match.groupValues[2] == CTRL_ALT) "\u001b$control" else control
        }
    return if (rewritten == text) bytes else rewritten.toByteArray(Charsets.ISO_8859_1)
}

private const val ESC: Byte = 0x1b

// ESC [ codepoint ; modifier u, for A to Z (65 to 90), [ (91) and a to z (97 to 122). The modifier is
// xterm's: 1 plus the Shift (1), Alt (2) and Ctrl (4) bits, so 5 is Ctrl and 7 is Ctrl and Alt.
private val CTRL_KEY = Regex("\u001b\\[(6[5-9]|[78][0-9]|9[01]|9[7-9]|1[01][0-9]|12[0-2]);([57])u")
private const val CTRL_ALT = "7"

// A control byte is the character's low five bits: C and c give 0x03, [ gives ESC.
private const val CONTROL_MASK = 0x1f
