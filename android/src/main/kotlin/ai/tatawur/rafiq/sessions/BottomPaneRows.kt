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
 * @property quickRepliesPx the quick reply chips and the gap above the composer.
 */
internal data class BottomPaneHeights(
    val fixedPx: Int,
    val approvalMinPx: Int,
    val tabsPx: Int,
    val quickRepliesPx: Int,
)

/**
 * Decides which optional rows fit in a bottom pane of [paneHeightPx] when a pinned approval must
 * keep its minimum height. The thread tabs go first, then the quick replies: an approval you cannot
 * read or answer holds the agent up, while a thread switch can wait until it is answered. A pane
 * too short even for the approval shows neither row.
 *
 * With no approval waiting, the wanted rows all show, since nothing they could squeeze needs room.
 */
internal fun bottomPaneRows(
    paneHeightPx: Int,
    heights: BottomPaneHeights,
    hasApproval: Boolean,
    wantsTabs: Boolean,
    wantsQuickReplies: Boolean,
): BottomPaneRows {
    val wanted = BottomPaneRows(tabs = wantsTabs, quickReplies = wantsQuickReplies)
    if (!hasApproval) return wanted
    val room = paneHeightPx - heights.fixedPx - heights.approvalMinPx

    fun height(rows: BottomPaneRows) =
        (if (rows.tabs) heights.tabsPx else 0) + (if (rows.quickReplies) heights.quickRepliesPx else 0)
    val none = BottomPaneRows(tabs = false, quickReplies = false)
    return listOf(wanted, wanted.copy(tabs = false)).firstOrNull { height(it) <= room } ?: none
}
