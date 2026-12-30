package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.MessageRole
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import org.junit.jupiter.api.Test
import java.lang.ref.Reference
import java.lang.ref.WeakReference
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The chat list keeps items that left the screen for reuse, and each keeps the lambdas it was drawn from. A window of
 * an earlier conversation that "Load older" replaced must not stay alive through them (ADR 0023). On the emulator, five
 * taps in a row once held 45 to 50 MB of live heap where one window takes it to about 30.
 */
class ChatRowsTest {
    /** Keeps what the list would keep: the lambdas each item was declared with. */
    private class KeptItems : LazyListScope {
        val keys = mutableListOf<(Int) -> Any>()
        val contents = mutableListOf<@Composable LazyItemScope.(Int) -> Unit>()

        override fun items(
            count: Int,
            key: ((index: Int) -> Any)?,
            contentType: (index: Int) -> Any?,
            itemContent: @Composable LazyItemScope.(index: Int) -> Unit,
        ) {
            keys += requireNotNull(key)
            contents += itemContent
        }
    }

    private fun window(
        name: String,
        size: Int,
    ): List<TimelineRow> =
        List(size) {
            TimelineRow.Single(
                TimelineItem.Message(
                    "$name-$it",
                    it.toLong(),
                    MessageRole.AGENT,
                    listOf(ContentBlock.Markdown(name)),
                    false,
                ),
            )
        }

    @Test
    fun items_kept_for_reuse_do_not_keep_the_rows_of_a_window_that_was_replaced() {
        val rows = mutableStateOf(window("old", WINDOW))
        val replaced = WeakReference(rows.value)
        val kept = KeptItems()
        kept.chatRows(rows, rows.value.size) {}

        rows.value = window("older", WINDOW)
        repeat(GC_TRIES) {
            if (replaced.get() != null) System.gc()
        }

        assertNull(replaced.get(), "the replaced window is still held by items kept for reuse")
        // What they do read is the newest list.
        assertEquals("message|older-0", kept.keys.single()(0))
        Reference.reachabilityFence(kept)
    }

    private companion object {
        const val WINDOW = 500
        const val GC_TRIES = 10
    }
}
