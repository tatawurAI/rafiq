package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.R
import android.content.Context
import androidx.annotation.StringRes

// The words for the cover widget's quick replies and answer notes, shared by the widget and its activities.

/** The text a quick reply sends and shows. */
@StringRes
internal fun replyText(reply: CoverReply): Int =
    when (reply) {
        CoverReply.YES -> R.string.quick_reply_yes
        CoverReply.RUN_TESTS -> R.string.quick_reply_tests
    }

/** What [note] says on its card. */
internal fun noteText(
    context: Context,
    note: CoverNote,
): String =
    context.getString(
        when (note) {
            CoverNote.SENT -> R.string.push_result_sent
            CoverNote.ALREADY_ANSWERED -> R.string.push_result_already_answered
            CoverNote.BUSY -> R.string.cover_note_busy
            CoverNote.UNREACHABLE -> R.string.cover_note_unreachable
            CoverNote.FAILED -> R.string.cover_note_failed
        },
    )
