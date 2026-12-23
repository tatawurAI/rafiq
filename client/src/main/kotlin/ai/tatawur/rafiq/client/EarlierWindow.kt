package ai.tatawur.rafiq.client

import ai.tatawur.rafiq.client.sync.estimatedBytes

/**
 * This window of an open earlier conversation, with room made for one more page read the way [page] goes (ADR 0023).
 * When the window and a page of [pageBytes] would hold more than [windowBytes], the window lets go of its far end
 * first: its newest items for "Load older", which then wait behind "Load newer", or its oldest for "Load newer". The
 * same window when it has room.
 *
 * The view calls this before it reads, and shows the smaller window while the page is read, so the window it let go
 * of is not held beside the page.
 */
fun EarlierHistory.roomFor(
    page: EarlierPage,
    windowBytes: Long = EARLIER_WINDOW_BYTES,
    pageBytes: Long = EARLIER_PAGE_BYTES,
): EarlierHistory {
    val budget = windowBytes - pageBytes
    val items = timelines.values.flatten()
    var bytes = items.sumOf { it.estimatedBytes() }
    if (bytes <= budget) return this
    val older = page == EarlierPage.OLDER
    var cut = if (older) untilSeq else fromSeq
    for (item in if (older) items.sortedByDescending { it.seq } else items.sortedBy { it.seq }) {
        if (bytes <= budget) break
        bytes -= item.estimatedBytes()
        cut = if (older) item.seq else item.seq + 1
    }
    val kept: (TimelineItem) -> Boolean = if (older) ({ it.seq < cut }) else ({ it.seq >= cut })
    val gone = timelines[threadId].orEmpty().count { it is TimelineItem.Message && !kept(it) }
    val left = timelines.mapValues { (_, list) -> list.filter(kept) }.filterValues { it.isNotEmpty() }
    return if (older) {
        copy(
            timelines = left,
            untilSeq = cut,
            newerHidden = newerHidden + gone,
            notShown = notShown + gone,
            failed = null,
        )
    } else {
        copy(timelines = left, fromSeq = cut, hasOlder = true, notShown = notShown + gone, failed = null)
    }
}

/** What this window holds, by the estimate of ADR 0022. */
fun EarlierHistory.heldBytes(): Long = timelines.values.sumOf { it.estimatedBytes() }

/**
 * What one read of an open earlier conversation may hold, by the estimate of ADR 0022: its first page, and each page
 * "Load older" or "Load newer" reads into what the window left (ADR 0023).
 */
const val EARLIER_PAGE_BYTES = 12L * 1024 * 1024

/**
 * What the open row's window may hold in all, across the pages it read, by the same estimate (ADR 0023). Chosen with
 * the page so that a 100,000-event session stays near 40 MB of live heap while you page, on top of the kept folds.
 */
const val EARLIER_WINDOW_BYTES = 24L * 1024 * 1024
