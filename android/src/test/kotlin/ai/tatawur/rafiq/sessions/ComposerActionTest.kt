package ai.tatawur.rafiq.sessions

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ComposerActionTest {
    @Test
    fun the_round_button_is_the_mic_until_there_is_something_to_send() {
        assertEquals(ComposerAction.DICTATE, composerAction("", canSend = false, listening = false))
        assertEquals(ComposerAction.SEND, composerAction("run the tests", canSend = true, listening = false))
        assertEquals(ComposerAction.SEND, composerAction("", canSend = true, listening = false), "an image alone")
    }

    @Test
    fun it_stays_the_mic_while_you_dictate_so_you_can_stop() {
        assertEquals(ComposerAction.DICTATE, composerAction("run the", canSend = true, listening = true))
    }

    @Test
    fun a_typed_message_that_must_wait_for_the_agent_keeps_a_disabled_send() {
        assertEquals(ComposerAction.SEND, composerAction("then the README", canSend = false, listening = false))
    }

    @Test
    fun without_dictation_it_is_always_send() {
        assertEquals(ComposerAction.SEND, composerAction("", canSend = false, listening = null))
    }
}
