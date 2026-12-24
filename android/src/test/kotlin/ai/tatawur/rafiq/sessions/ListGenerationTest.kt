package ai.tatawur.rafiq.sessions

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** The key that starts the chat list afresh for a new earlier window, without losing what its items saved. */
class ListGenerationTest {
    private val opened = EarlierWindowKey("t-main", start = 50, fromSeq = 30, untilSeq = 50)
    private val older = EarlierWindowKey("t-main", start = 50, fromSeq = 10, untilSeq = 40)

    @Test
    fun a_new_window_is_a_new_key_with_the_same_hash() {
        assertEquals(ListGeneration(opened), ListGeneration(opened.copy()))
        assertNotEquals(ListGeneration(opened), ListGeneration(older))
        assertNotEquals(ListGeneration(opened), ListGeneration(null))
        // Items save their values under a hash of the keys around them, so it must not move with the window.
        assertEquals(ListGeneration(opened).hashCode(), ListGeneration(older).hashCode())
        assertEquals(ListGeneration(opened).hashCode(), ListGeneration(null).hashCode())
    }
}
