package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.protocol.api.FileKind
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class FolderListKeysTest {
    private val entries = listOf("more", "truncated", "src").map { FileEntry(it, FileKind.FILE) }

    // Two equal keys in one LazyColumn crash the app, and a folder may hold files named like the footers.
    @Test
    fun entries_named_like_the_footers_keep_their_keys_apart() {
        val paged = folderListKeys(FolderPage(entries, nextCursor = "c1", truncated = false))
        val cut = folderListKeys(FolderPage(entries, nextCursor = null, truncated = true))

        assertEquals(paged.size, paged.toSet().size, "$paged")
        assertEquals(cut.size, cut.toSet().size, "$cut")
        assertEquals(entries.size + 1, paged.size)
        assertEquals(entries.size + 1, cut.size)
    }
}
