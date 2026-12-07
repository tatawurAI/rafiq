package ai.tatawur.rafiq.sessions

/**
 * Which optional rows the Flex Mode bottom pane shows above the composer.
 */
internal data class BottomPaneRows(
    val tabs: Boolean,
    val quickReplies: Boolean,
)

/**
 * The heights [bottomPaneRows] weighs, in pixels.
 *
 * @property fixedPx what the pane always holds: its padding and the composer.
 * @property approvalMinPx the least a pinned approval needs to show its request line and first row
 *   of buttons.
 * @property tabsPx the thread tabs and the line under them.
 */
internal data class BottomPaneHeights(
    val fixedPx: Int,
    val approvalMinPx: Int,
    val tabsPx: Int,
)

/**
 * Decides which optional rows show in a bottom pane of [paneHeightPx].
 *
 * The quick replies show only while no approval waits, as in [SessionComposer], so "Yes, go ahead"
 * can never be mistaken for an answer. With an approval waiting, the thread tabs show only if the
 * approval keeps its minimum height beside them: an approval you cannot read or answer holds the
 * agent up, while a thread switch can wait until it is answered.
 *
 * With no approval waiting, the wanted rows all show, since nothing they could squeeze needs room.
 */
internal fun bottomPaneRows(
    paneHeightPx: Int,
    heights: BottomPaneHeights,
    hasApproval: Boolean,
    wantsTabs: Boolean,
): BottomPaneRows {
    if (!hasApproval) return BottomPaneRows(tabs = wantsTabs, quickReplies = true)
    val room = paneHeightPx - heights.fixedPx - heights.approvalMinPx
    return BottomPaneRows(tabs = wantsTabs && heights.tabsPx <= room, quickReplies = false)
}
