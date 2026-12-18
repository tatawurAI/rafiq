package ai.tatawur.rafiq.client.terminal

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The emulator writes Ctrl with a capital, or with `i`, `j`, `m` and `[`, as `CSI <codepoint> ; 5 u`,
 * which a shell ignores. Ctrl from the key row with a capital from the keyboard must still be the
 * control byte, as xterm sends it.
 */
class CtrlKeysTest {
    private fun up(text: String): String = String(xtermControlKeys(text.toByteArray()), Charsets.ISO_8859_1)

    @Test
    fun ctrl_with_a_capital_letter_is_the_control_byte() {
        assertEquals("\u0003", up("\u001b[67;5u"))
        assertEquals("\u0001", up("\u001b[65;5u"))
        assertEquals("\u001a", up("\u001b[90;5u"))
    }

    @Test
    fun ctrl_with_i_j_m_and_bracket_is_tab_line_feed_enter_and_escape() {
        assertEquals("\t", up("\u001b[105;5u"))
        assertEquals("\n", up("\u001b[106;5u"))
        assertEquals("\r", up("\u001b[109;5u"))
        assertEquals("\u001b", up("\u001b[91;5u"))
        assertEquals("\t", up("\u001b[73;5u"))
    }

    @Test
    fun ctrl_and_alt_with_a_letter_is_escape_then_the_control_byte() {
        assertEquals("\u001b\u0003", up("\u001b[67;7u"))
        assertEquals("\u001b\r", up("\u001b[109;7u"))
    }

    @Test
    fun a_translated_key_keeps_its_place_among_other_keys() {
        assertEquals("a\u0003b\u0012", up("a\u001b[67;5ub\u001b[82;5u"))
        assertContentEquals("é\u0003ü".toByteArray(), xtermControlKeys("é\u001b[67;5uü".toByteArray()))
    }

    @Test
    fun other_csi_u_keys_and_other_sequences_pass_unchanged() {
        val untouched =
            listOf(
                // Ctrl with a digit or punctuation, Alt alone, Shift with space: the program may read these.
                "\u001b[50;5u",
                "\u001b[1067;5u",
                "\u001b[46;5u",
                "\u001b[67;3u",
                "\u001b[32;2u",
                // Ctrl and Shift together never reach here for a letter, so it stays as it is.
                "\u001b[67;6u",
                // Arrows, a bracketed paste start, a lone Esc, Alt with c, and a sequence cut off at the end.
                "\u001b[1;5A",
                "\u001b[200~",
                "\u001b",
                "\u001bc",
                "\u001b[67;5",
                "plain text",
            )
        for (sequence in untouched) assertEquals(sequence, up(sequence), "changed: ${sequence.drop(1)}")
    }
}
