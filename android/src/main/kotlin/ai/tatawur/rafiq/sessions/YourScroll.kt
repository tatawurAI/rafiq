package ai.tatawur.rafiq.sessions

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/**
 * Counts the scrolls the screen makes itself, such as a scroll to the end or "Jump to it", while they run. Any other
 * scroll of the list is yours, whatever moved it: a drag, a mouse wheel, a keyboard or TalkBack. It is snapshot
 * state, so a reader sees it change in the same snapshot as the list's own scroll state.
 */
@Stable
internal class ScreenScrolls {
    private var running by mutableIntStateOf(0)

    /** True while one of the screen's own scrolls runs. */
    val active: Boolean get() = running > 0

    /** Runs [scroll], which moves the list, as one of the screen's own scrolls. */
    suspend fun <T> run(scroll: suspend () -> T): T {
        running++
        try {
            return scroll()
        } finally {
            running--
        }
    }
}

/**
 * Tells your own scrolls apart from the screen's, so the chat rule hears when one starts and when it settles. A
 * drag says so at once. Any other scroll counts as yours when the list scrolls while none of the screen's own
 * scrolls runs. Yours settles when the list stops scrolling, after its fling.
 */
internal class YourScroll {
    private var yours = false

    /** What the rule hears. */
    enum class Change { STARTED, SETTLED }

    /** You started a drag. */
    fun dragStarted(): Change? = start()

    /** The list started or stopped scrolling. [screens] is true while one of the screen's own scrolls runs. */
    fun progress(
        inProgress: Boolean,
        screens: Boolean,
    ): Change? =
        when {
            inProgress && !screens -> start()
            !inProgress && yours -> Change.SETTLED.also { yours = false }
            else -> null
        }

    private fun start(): Change? = if (yours) null else Change.STARTED.also { yours = true }
}
