package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.ThreadTab
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.ui.components.StatusDot
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Badge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp

/**
 * The thread strip: the main thread first, then helpers in the order they appeared. Each tab has a
 * status dot, and a count badge while approvals on that thread wait on you. Long helper titles are
 * cut to [MAX_TAB_TITLE] characters so one helper cannot crowd out the rest. It scrolls sideways
 * when the threads do not fit.
 *
 * @param threads the tabs to show, already picked by [ai.tatawur.rafiq.client.threadTabRow].
 * @param earlier how many threads were left out. More than zero adds one last tab that shows them.
 */
@Composable
fun ThreadTabs(
    threads: List<ThreadTab>,
    selectedId: String?,
    onSelect: (threadId: String) -> Unit,
    modifier: Modifier = Modifier,
    earlier: Int = 0,
    onShowEarlier: () -> Unit = {},
) {
    val selectedIndex = threads.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    val colors = RafiqTheme.colors
    PrimaryScrollableTabRow(
        selectedTabIndex = selectedIndex,
        modifier = modifier,
        containerColor = colors.ground,
        contentColor = colors.text,
        edgePadding = RafiqTheme.spacing.small,
        indicator = {
            TabRowDefaults.PrimaryIndicator(
                modifier = Modifier.tabIndicatorOffset(selectedIndex, matchContentSize = true),
                width = Dp.Unspecified,
                height = RafiqTheme.spacing.tabIndicator,
                color = colors.accent,
            )
        },
        divider = {},
    ) {
        threads.forEach { thread ->
            val selected = thread.id == selectedId
            val title = threadTabLabel(thread)
            val waiting =
                if (thread.openApprovals > 0) {
                    pluralStringResource(R.plurals.thread_needs_you, thread.openApprovals, thread.openApprovals)
                } else {
                    null
                }
            Tab(
                selected = selected,
                onClick = { onSelect(thread.id) },
                modifier =
                    Modifier
                        .heightIn(min = RafiqTheme.spacing.minTouchTarget)
                        .widthIn(min = RafiqTheme.spacing.minTouchTarget)
                        .semantics { if (waiting != null) contentDescription = "$title, $waiting" },
                selectedContentColor = colors.text,
                unselectedContentColor = colors.textMuted,
            ) {
                ThreadTabLabel(thread, title, selected)
            }
        }
        if (earlier > 0) EarlierTab(earlier, onShowEarlier)
    }
}

/** The tab standing for [count] threads left out of the row. It is never the selected one. */
@Composable
private fun EarlierTab(
    count: Int,
    onClick: () -> Unit,
) {
    val description = pluralStringResource(R.plurals.threads_earlier_description, count, count)
    Tab(
        selected = false,
        onClick = onClick,
        modifier =
            Modifier
                .heightIn(min = RafiqTheme.spacing.minTouchTarget)
                .widthIn(min = RafiqTheme.spacing.minTouchTarget)
                .semantics { contentDescription = description },
        unselectedContentColor = RafiqTheme.colors.textMuted,
    ) {
        Text(
            text = pluralStringResource(R.plurals.threads_earlier, count, count),
            modifier = Modifier.padding(horizontal = RafiqTheme.spacing.smallMedium),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
        )
    }
}

/** The row of thread tabs for this session, with its "earlier" tab when some are left out. */
@Composable
internal fun SessionThreadTabs(
    state: SessionUiState,
    actions: SessionActions,
) {
    ThreadTabs(
        threads = state.tabs,
        selectedId = state.selectedThread?.id,
        onSelect = actions.onSelectThread,
        earlier = state.earlierTabs,
        onShowEarlier = actions.onShowEarlierTabs,
    )
}

/** A tab's status dot, title and waiting count. */
@Composable
private fun ThreadTabLabel(
    thread: ThreadTab,
    title: String,
    selected: Boolean,
) {
    val colors = RafiqTheme.colors
    Row(
        modifier = Modifier.padding(horizontal = RafiqTheme.spacing.smallMedium),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small),
    ) {
        if (thread.kind != ThreadKind.MAIN) StatusDot(thread.status, describe = true)
        Text(
            text = title,
            style =
                MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (thread.openApprovals > 0) {
            Badge(containerColor = colors.needsYou, contentColor = colors.ground) {
                Text(thread.openApprovals.toString())
            }
        }
    }
}

/**
 * A line under the tabs, on the main thread, while subagents work: how many, in the working colour. A tap opens
 * the first, so work that the main thread's own timeline does not show is one tap away.
 */
@Composable
fun SubagentsWorkingLine(
    count: Int,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = RafiqTheme.spacing
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = spacing.minTouchTarget)
                .clickable(onClickLabel = stringResource(R.string.subagents_working_open), onClick = onOpen)
                .padding(horizontal = spacing.medium),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.small),
    ) {
        StatusDot(AgentState.WORKING)
        Text(
            text = pluralStringResource(R.plurals.subagents_working, count, count),
            style = MaterialTheme.typography.bodySmall,
            color = RafiqTheme.colors.accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The tab's label. The main thread is always "Main": the bridge names it after the session, which
 * the header already shows. Helper threads keep their own titles.
 */
@Composable
private fun threadTabLabel(thread: ThreadTab): String =
    if (thread.kind == ThreadKind.MAIN) stringResource(R.string.thread_main) else tabTitle(thread.title)

/** [title] cut to [MAX_TAB_TITLE] characters, ending in an ellipsis when it was longer. */
internal fun tabTitle(title: String): String =
    if (title.length <= MAX_TAB_TITLE) title else title.take(MAX_TAB_TITLE - 1).trimEnd() + "\u2026"

private const val MAX_TAB_TITLE = 18

@Preview(name = "Thread tabs", widthDp = 360)
@Composable
private fun ThreadTabsPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column {
                ThreadTabs(
                    threads =
                        listOf(
                            ThreadTab("m", null, ThreadKind.MAIN, "Main", AgentState.WAITING_ON_YOU, 1),
                            ThreadTab("r", "m", ThreadKind.SUBAGENT, "Forecast API research", AgentState.WORKING, 0),
                            ThreadTab("t", "m", ThreadKind.SUBAGENT, "Test writer", AgentState.DONE, 0),
                        ),
                    selectedId = "m",
                    onSelect = {},
                    earlier = 4,
                )
                SubagentsWorkingLine(count = 1, onOpen = {})
                SubagentsWorkingLine(count = 3, onOpen = {})
            }
        }
    }
}
