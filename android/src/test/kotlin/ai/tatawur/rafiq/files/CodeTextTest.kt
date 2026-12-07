package ai.tatawur.rafiq.files

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CodeTextTest {
    @Test
    fun a_huge_line_continues_on_rows_no_longer_than_the_cap() {
        // A minified file: one line far over the cap, then a short one.
        val code = CodeText.ofFile(listOf("x".repeat(MAX_ROW_CHARS * 2 + 5), "end"))

        assertTrue(code.lines.all { it.text.length <= MAX_ROW_CHARS })
        assertEquals(listOf(1, null, null, 2), code.lines.map { it.number })
        assertEquals(MAX_ROW_CHARS, code.longest)
    }

    @Test
    fun a_huge_added_line_keeps_its_tone_on_every_row_and_its_marker_once() {
        val patch = parsePatch("@@ -0,0 +1 @@\n+" + "y".repeat(MAX_ROW_CHARS + 1) + "\n")

        val rows = CodeText.ofPatch(patch).lines.drop(1)

        assertEquals(listOf(CodeTone.ADDED, CodeTone.ADDED), rows.map { it.tone })
        assertEquals(listOf("+", ""), rows.map { it.marker })
        assertEquals(listOf(1, null), rows.map { it.number })
    }

    @Test
    fun the_gutter_fits_the_widest_line_number_and_headers_are_left_out() {
        val code = CodeText.ofPatch(parsePatch("diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -99,2 +99,2 @@\n x\n-y\n+z\n"))

        assertEquals(3, code.digits)
        assertEquals(
            listOf(CodeTone.HUNK, CodeTone.PLAIN, CodeTone.REMOVED, CodeTone.ADDED),
            code.lines.map { it.tone },
        )
    }
}
