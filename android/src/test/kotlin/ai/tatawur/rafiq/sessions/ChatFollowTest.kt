package ai.tatawur.rafiq.sessions

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatFollowTest {
    private val readingUp = ChatFollow(lastSeenKey = "m1").userSettled(atBottom = false).next

    @Test
    fun sending_scrolls_to_the_bottom_even_while_reading_higher_up() {
        val step = readingUp.contentChanged("m2").next.sent()

        assertTrue(step.scrollToEnd)
        assertTrue(step.next.following)
        assertFalse(step.next.newBelow)
    }

    @Test
    fun a_message_arriving_while_at_the_bottom_scrolls_to_it() {
        val step = ChatFollow(lastSeenKey = "m1").contentChanged("m2")

        assertTrue(step.scrollToEnd)
        assertFalse(step.next.newBelow)
    }

    @Test
    fun a_message_arriving_while_scrolled_up_stays_put_and_raises_the_pill() {
        val step = readingUp.contentChanged("m2")

        assertFalse(step.scrollToEnd)
        assertTrue(step.next.newBelow)
    }

    @Test
    fun the_last_message_growing_while_scrolled_up_is_not_a_new_message() {
        val step = readingUp.contentChanged("m1")

        assertFalse(step.scrollToEnd)
        assertFalse(step.next.newBelow)
    }

    @Test
    fun returning_to_chat_scrolls_only_if_you_were_at_the_bottom() {
        assertTrue(ChatFollow().returned().scrollToEnd)

        val back = readingUp.returned()
        assertFalse(back.scrollToEnd)
        assertEquals(readingUp, back.next)
    }

    @Test
    fun the_pill_scrolls_to_the_bottom_and_reaching_the_bottom_by_hand_clears_it() {
        val withPill = readingUp.contentChanged("m2").next

        val tapped = withPill.jumpedToLatest()
        assertTrue(tapped.scrollToEnd)
        assertFalse(tapped.next.newBelow)

        val scrolledDown = withPill.userSettled(atBottom = true).next
        assertTrue(scrolledDown.following)
        assertFalse(scrolledDown.newBelow)
    }

    // Seen on the phone: tapping the composer opened the keyboard, the list kept its top in place, and the latest
    // messages slid under the composer with no button to get back.
    @Test
    fun a_list_that_follows_goes_back_to_the_bottom_when_the_keyboard_shrinks_it() {
        assertTrue(ChatFollow().resized(atBottom = false).scrollToEnd)
        assertFalse(ChatFollow().resized(atBottom = true).scrollToEnd)
    }

    @Test
    fun a_resize_while_reading_higher_up_keeps_your_place() {
        val step = readingUp.resized(atBottom = false)

        assertFalse(step.scrollToEnd)
        assertEquals(readingUp, step.next)
    }

    // Seen on the phone: a reply that streamed while you scrolled up pulled the list back to the bottom as your fling
    // stopped, so you could not read higher up until the reply ended.
    @Test
    fun a_reply_that_grows_during_your_drag_does_not_scroll_to_the_end() {
        val dragging = ChatFollow(lastSeenKey = "m1").userStarted().next

        assertFalse(dragging.contentChanged("m1").scrollToEnd, "the reply grew")
        assertFalse(dragging.resized(atBottom = false).scrollToEnd, "the last message grew taller")
    }

    // A drag that Chat left mid-way, for Terminal or a fold, never settles. It must not keep the list from following.
    @Test
    fun coming_back_to_chat_ends_a_drag_that_never_settled() {
        val back =
            ChatFollow(lastSeenKey = "m1")
                .userStarted()
                .next
                .returned()
                .next

        assertTrue(back.contentChanged("m1").scrollToEnd)
    }

    // A scroll that stopped a few pixels short of the bottom counts as at the bottom. Left there, the list would follow
    // with the jump button showing until the next message arrived.
    @Test
    fun a_scroll_that_settles_just_short_of_the_bottom_is_taken_the_rest_of_the_way() {
        val step = readingUp.userSettled(atBottom = true, shortOfBottom = true)

        assertTrue(step.scrollToEnd)
        assertTrue(step.next.following)
        assertFalse(readingUp.userSettled(atBottom = true, shortOfBottom = false).scrollToEnd, "already at the bottom")
        assertFalse(readingUp.userSettled(atBottom = false, shortOfBottom = true).scrollToEnd, "reading higher up")
    }

    @Test
    fun a_drag_that_settles_at_the_bottom_follows_again() {
        val settled =
            ChatFollow(lastSeenKey = "m1")
                .userStarted()
                .next
                .userSettled(atBottom = true)
                .next

        assertTrue(settled.contentChanged("m1").scrollToEnd)
        assertTrue(settled.resized(atBottom = false).scrollToEnd)
    }

    @Test
    fun a_message_that_arrives_during_a_drag_that_ends_higher_up_raises_the_pill() {
        val step = ChatFollow(lastSeenKey = "m1").userStarted().next.contentChanged("m2")

        assertFalse(step.scrollToEnd)
        assertTrue(
            step.next
                .userSettled(atBottom = false)
                .next.newBelow,
        )
    }

    @Test
    fun the_jump_button_shows_whenever_the_list_is_above_its_bottom_unless_the_pill_does() {
        assertFalse(ChatFollow().showsJump(atBottom = true))
        assertTrue(ChatFollow().showsJump(atBottom = false), "the list follows but ended up above its bottom")
        assertTrue(readingUp.showsJump(atBottom = false))
        assertFalse(readingUp.contentChanged("m2").next.showsJump(atBottom = false), "the pill shows instead")
    }

    @Test
    fun opening_a_card_higher_up_does_not_move_the_bottom_but_the_keyboard_and_new_items_do() {
        val atBottom = ListShape(viewportHeight = 1600, itemCount = 12, lastItemHeight = 300, lastItemEnd = 1600)

        assertFalse(atBottom.copy(lastItemHeight = null, lastItemEnd = null).movesTheBottom(atBottom), "card opened")
        assertFalse(atBottom.copy(lastItemEnd = 1900).movesTheBottom(atBottom), "a card above was opened")
        assertTrue(atBottom.copy(viewportHeight = 900).movesTheBottom(atBottom), "the keyboard opened")
        assertTrue(atBottom.copy(itemCount = 13, lastItemHeight = null).movesTheBottom(atBottom), "a new item")
        assertTrue(atBottom.copy(lastItemHeight = 420).movesTheBottom(atBottom), "the last message grew")
    }
}
