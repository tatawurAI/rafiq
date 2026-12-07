package ai.tatawur.rafiq.files

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class PatchLinesTest {
    @Test
    fun a_patch_splits_into_classified_lines_with_their_numbers() {
        val patch =
            """
            diff --git a/src/Units.kt b/src/Units.kt
            index 1111111..2222222 100644
            --- a/src/Units.kt
            +++ b/src/Units.kt
            @@ -3,3 +3,3 @@ object Units {
                 val metric = true
            -    val kelvin = false
            +    val kelvin = true
                 val wind = "kmh"
            """.trimIndent() + "\n"

        val lines = parsePatch(patch)

        assertEquals(
            listOf(
                PatchLineKind.HEADER,
                PatchLineKind.HEADER,
                PatchLineKind.HEADER,
                PatchLineKind.HEADER,
                PatchLineKind.HUNK,
                PatchLineKind.CONTEXT,
                PatchLineKind.REMOVED,
                PatchLineKind.ADDED,
                PatchLineKind.CONTEXT,
            ),
            lines.map { it.kind },
        )
        assertEquals(PatchLine(PatchLineKind.CONTEXT, "    val metric = true", 3, 3), lines[5])
        assertEquals(PatchLine(PatchLineKind.REMOVED, "    val kelvin = false", oldNumber = 4), lines[6])
        assertEquals(PatchLine(PatchLineKind.ADDED, "    val kelvin = true", newNumber = 4), lines[7])
        assertEquals(PatchLine(PatchLineKind.CONTEXT, "    val wind = \"kmh\"", 5, 5), lines[8])
    }

    @Test
    fun lines_inside_a_hunk_that_look_like_file_headers_stay_changes() {
        // A removed Markdown rule and an added "++" line read like --- and +++ headers.
        val patch =
            """
            @@ -1,2 +1,2 @@
            --- a rule
            +++ counter
             end
            """.trimIndent()

        val lines = parsePatch(patch)

        assertEquals(
            listOf(PatchLineKind.HUNK, PatchLineKind.REMOVED, PatchLineKind.ADDED, PatchLineKind.CONTEXT),
            lines.map { it.kind },
        )
        assertEquals("-- a rule", lines[1].text)
        assertEquals("++ counter", lines[2].text)
    }

    @Test
    fun a_second_file_after_a_finished_hunk_gets_its_own_headers() {
        val patch =
            """
            diff --git a/a.txt b/a.txt
            --- a/a.txt
            +++ b/a.txt
            @@ -1 +1 @@
            -old
            +new
            \ No newline at end of file
            diff --git a/b.png b/b.png
            Binary files a/b.png and b/b.png differ
            """.trimIndent()

        val kinds = parsePatch(patch).map { it.kind }

        assertEquals(
            listOf(
                PatchLineKind.HEADER,
                PatchLineKind.HEADER,
                PatchLineKind.HEADER,
                PatchLineKind.HUNK,
                PatchLineKind.REMOVED,
                PatchLineKind.ADDED,
                PatchLineKind.NOTE,
                PatchLineKind.HEADER,
                PatchLineKind.META,
            ),
            kinds,
        )
    }

    @Test
    fun an_empty_patch_has_no_lines() {
        assertEquals(emptyList(), parsePatch(""))
    }

    @Test
    fun file_lines_drop_the_final_line_break_and_windows_line_ends() {
        assertEquals(listOf("one", "two", ""), fileLines("one\r\ntwo\r\n\n"))
        assertEquals(emptyList(), fileLines(""))
    }
}
