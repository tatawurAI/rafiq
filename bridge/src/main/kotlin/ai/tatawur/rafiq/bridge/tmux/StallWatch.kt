package ai.tatawur.rafiq.bridge.tmux

/**
 * Tells a control client when tmux may be holding lines back, so it can nudge tmux with a command that changes
 * nothing.
 *
 * tmux can stop writing to a control client with lines still queued. When it pauses a pane from inside its own
 * write callback, it drops the pane's queued output, but the lines queued behind that output stay where they are,
 * and tmux writes nothing more until something new is queued. Those lines can be the reply the client is waiting
 * for, or the `%pause` itself, so the view either fails to attach or freezes on a paused pane. Any command makes
 * tmux write again, because its reply is queued like any other line.
 *
 * So after a quiet spell of [quietNanos], one nudge is due when a reply is outstanding, or when something other
 * than a nudge was read since the last one. Replies to nudges alone never make another nudge due, so a quiet view
 * stays quiet. Times are [System.nanoTime] values, passed in.
 *
 * @param start when the client started, which counts as its first line.
 */
internal class StallWatch(
    private val quietNanos: Long,
    start: Long,
) {
    private var lastLine = start
    private var readSinceNudge = false

    /** A line came from tmux. [fromNudge] is true for the lines of a reply to a nudge. */
    @Synchronized
    fun lineRead(
        now: Long,
        fromNudge: Boolean,
    ) {
        lastLine = now
        if (!fromNudge) readSinceNudge = true
    }

    /** True when the caller should nudge tmux now. Counts the nudge as sent. */
    @Synchronized
    fun nudgeDue(
        now: Long,
        awaitingReply: Boolean,
    ): Boolean {
        if (now - lastLine < quietNanos || !(awaitingReply || readSinceNudge)) return false
        readSinceNudge = false
        // The next nudge waits for another quiet spell, whatever the reply to this one does.
        lastLine = now
        return true
    }
}
