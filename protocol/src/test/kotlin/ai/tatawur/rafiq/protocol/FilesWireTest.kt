package ai.tatawur.rafiq.protocol

import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileContent
import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.protocol.api.FileKind
import ai.tatawur.rafiq.protocol.api.FileListing
import ai.tatawur.rafiq.protocol.api.GitDiff
import kotlinx.serialization.KSerializer
import kotlin.test.Test
import kotlin.test.assertEquals

/** The file and diff bodies the app's viewer reads: their wire shape, and tolerance of what a newer bridge adds. */
class FilesWireTest {
    @Test
    fun a_listing_has_the_wire_shape_the_app_reads() {
        val listing =
            FileListing(
                path = "src",
                entries =
                    listOf(
                        FileEntry("main", FileKind.FOLDER),
                        FileEntry("App.kt", FileKind.FILE, sizeBytes = 120),
                        FileEntry(".env", FileKind.FILE, sizeBytes = 40, withheld = true),
                    ),
                nextCursor = "App.kt",
            )

        val json = protocolJson.encodeToString(FileListing.serializer(), listing)

        assertEquals(
            """{"path":"src","entries":[{"name":"main","kind":"folder","link":false,"withheld":false},""" +
                """{"name":"App.kt","kind":"file","size_bytes":120,"link":false,"withheld":false},""" +
                """{"name":".env","kind":"file","size_bytes":40,"link":false,"withheld":true}],""" +
                """"next_cursor":"App.kt","truncated":false}""",
            json,
        )
        assertEquals(listing, protocolJson.decodeFromString(FileListing.serializer(), json))
    }

    @Test
    fun a_diff_and_a_file_survive_a_round_trip() {
        val diff =
            GitDiff(
                scope = DiffScope.STAGED,
                files = listOf(DiffFile("b.kt", oldPath = "a.kt", change = FileChangeKind.RENAMED, additions = 2)),
                patch = "diff --git a/a.kt b/b.kt\n",
                untracked = listOf("notes.md"),
            )
        val content = FileContent("README.md", sizeBytes = 6, text = "# Hi\n")

        assertEquals(diff, roundTrip(GitDiff.serializer(), diff))
        assertEquals(content, roundTrip(FileContent.serializer(), content))
    }

    private fun <T> roundTrip(
        serializer: KSerializer<T>,
        value: T,
    ): T = protocolJson.decodeFromString(serializer, protocolJson.encodeToString(serializer, value))

    @Test
    fun kinds_and_fields_from_a_newer_bridge_decode_without_error() {
        val listing =
            protocolJson.decodeFromString(
                FileListing.serializer(),
                """{"path":"","entries":[{"name":"fifo","kind":"pipe","mode":"0644"}],"owner":"someone"}""",
            )
        val diff =
            protocolJson.decodeFromString(
                GitDiff.serializer(),
                """{"scope":"merge_base","files":[{"path":"a.kt","change":"type_changed"}],"stat":{}}""",
            )

        assertEquals(FileKind.UNKNOWN, listing.entries.single().kind)
        assertEquals(DiffScope.UNKNOWN, diff.scope)
        assertEquals(FileChangeKind.UNKNOWN, diff.files.single().change)
    }
}
