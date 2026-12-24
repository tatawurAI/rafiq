package ai.tatawur.rafiq.sessions

/**
 * The chat scroll rule, as a value the timeline's scroll holder keeps. Sending always takes you to
 * the bottom. New content and coming back to Chat keep you at the bottom only if you were already
 * there. If you were reading higher up the list stays put, and new messages below raise a pill
 * instead.
 *
 * Each step returns the next value and whether the list must scroll to its end.
 *
 * @property following true while the list sits at the bottom and follows new content.
 * @property newBelow true when a message arrived below while you were reading higher up.
 * @property lastSeenKey the key of the newest item when the rule last looked, so content that only
 *   grows, or a screen that is shown again, is not mistaken for a new message.
 * @property dragging true from the start of your own drag until it and its fling settle. Nothing scrolls to the end
 *   meanwhile, so a reply that streams does not pull the list back down from under your finger, or just as your
 *   fling stops.
 */
internal data class ChatFollow(
    val following: Boolean = true,
    val newBelow: Boolean = false,
    val lastSeenKey: String? = null,
    val dragging: Boolean = false,
) {
    /** One step of the rule: the next value and whether the list must scroll to the bottom now. */
    data class Step(
        val next: ChatFollow,
        val scrollToEnd: Boolean,
    )

    /** You sent a message or a quick reply. */
    fun sent(): Step = Step(copy(following = true, newBelow = false, dragging = false), scrollToEnd = true)

    /** The newest item is now [lastKey], or it changed in place. */
    fun contentChanged(lastKey: String?): Step {
        if (following && !dragging) return Step(copy(lastSeenKey = lastKey), scrollToEnd = true)
        val arrived = lastKey != null && lastKey != lastSeenKey
        return Step(copy(newBelow = newBelow || arrived, lastSeenKey = lastKey), scrollToEnd = false)
    }

    /**
     * Chat is shown again, for example after Terminal or another screen. A drag that Chat left mid-way never settled,
     * so it no longer counts.
     */
    fun returned(): Step = Step(copy(dragging = false), scrollToEnd = following)

    /** You started to drag the list. */
    fun userStarted(): Step = Step(copy(dragging = true), scrollToEnd = false)

    /**
     * Your own scroll settled, at the bottom or not. One that counts as at the bottom but stopped [shortOfBottom], a
     * few pixels above it, is taken the rest of the way, so the jump button does not show for a list that follows.
     */
    fun userSettled(
        atBottom: Boolean,
        shortOfBottom: Boolean = false,
    ): Step =
        Step(
            copy(following = atBottom, newBelow = newBelow && !atBottom, dragging = false),
            scrollToEnd = atBottom && shortOfBottom,
        )

    /** You tapped "Jump to latest" or the new messages pill. */
    fun jumpedToLatest(): Step = sent()

    /** The screen brought an older item into view, for example after "Jump to it". */
    fun jumpedAway(): Step = Step(copy(following = false), scrollToEnd = false)

    /**
     * The list changed size, or its last item did, without your own scroll: the keyboard opened, the fold moved
     * or the last message grew. A list that follows goes back to the bottom, so your latest messages do not slide
     * under the composer.
     */
    fun resized(atBottom: Boolean): Step = Step(this, scrollToEnd = following && !dragging && !atBottom)

    /**
     * Whether the jump button shows: you are reading higher up, or the list sits above its bottom anyway. The new
     * messages pill shows instead when there is something new below.
     */
    fun showsJump(atBottom: Boolean): Boolean = !newBelow && (!following || !atBottom)
}
