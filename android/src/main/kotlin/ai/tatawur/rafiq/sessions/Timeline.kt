package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.EarlierPage
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.ThreadTab
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ContentBlock
import ai.tatawur.rafiq.protocol.MessageRole
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.ToolCallStatus
import ai.tatawur.rafiq.ui.components.ConnectionBanner
import ai.tatawur.rafiq.ui.components.FeedbackBar
import ai.tatawur.rafiq.ui.components.StatusDot
import ai.tatawur.rafiq.ui.components.statusLabel
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first

/**
 * The selected thread's items. It follows new content while you are at the bottom and stays put
 * once you scroll up, with a button to jump back down. Items are keyed by id, so a message that is
 * replaced or grows keeps its place.
 *
 * @param scroll the thread's scroll position, held by the screen.
 * @param pinnedAnsweredBelow true when the pinned approval's options show below the hinge, so its
 *   card here shows the request without them.
 * @param onPinnedCardOnScreen told whether the tool card that carries the pinned approval is
 *   mostly on screen, so the screen can hide the pinned copy.
 */
@Composable
internal fun Timeline(
    state: SessionUiState,
    actions: SessionActions,
    compact: Boolean,
    scroll: TimelineScroll,
    pinnedAnsweredBelow: Boolean,
    onPinnedCardOnScreen: (Boolean) -> Unit = {},
) {
    val spacing = RafiqTheme.spacing
    val items = state.timeline
    val rows = state.rows
    val progress = state.progress
    val echoes = state.echoes
    // The progress line and your unsent prompts follow the items, and the list ends with them.
    val trailing = (if (progress != null) 1 else 0) + echoes.size
    val listState = scroll.listState(rows.lastIndex + trailing)
    val lastIndex by rememberUpdatedState(rows.lastIndex + trailing)
    val offBottom by trackBottom(listState, scroll)
    ReportPinnedCard(listState, state.pinnedRow, onPinnedCardOnScreen)

    // Runs each time Chat is shown again, for example after Terminal or another screen.
    LaunchedEffect(Unit) { scroll.returned() }
    LaunchedEffect(items.size, items.lastOrNull(), echoes, progress != null) {
        if (state.scrollToKey == null) scroll.contentChanged(echoes.lastOrNull()?.clientId ?: items.lastOrNull()?.key)
    }
    LaunchedEffect(listState, scroll) {
        val end = ListEnd(listState, scroll.screenScrolls) { lastIndex }
        scroll.followEndRequests { newAsk -> settleAtEnd(end, newAsk) }
    }
    ScrollToKey(state.scrollToKey, rows, listState, scroll, actions.onScrolledToKey)

    val latestRows = rememberUpdatedState(rows)
    LaunchedEffect(listState) {
        if (!PerfMarks.awaitingSettle) return@LaunchedEffect
        snapshotFlow {
            latestRows.value.isNotEmpty() &&
                listState.layoutInfo.visibleItemsInfo
                    .isNotEmpty() &&
                !listState.canScrollForward
        }.first { it }
        PerfMarks.settled()
    }
    val pinnedId = state.pinned?.id
    val answering = state.answering
    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding =
                PaddingValues(
                    horizontal = spacing.medium,
                    vertical = if (compact) spacing.small else spacing.medium,
                ),
            verticalArrangement = Arrangement.spacedBy(spacing.smallMedium),
        ) {
            chatRows(latestRows, rows.size) { row ->
                TimelineRowItem(row, pinnedId, answering, pinnedAnsweredBelow, actions, scroll)
            }
            items(echoes, key = { "echo:${it.clientId}" }) { echo -> PromptEchoItem(echo) }
            if (progress != null) item(key = "progress") { ProgressLine(progress) }
        }
        val rule = scroll.rule
        val toBottom = Modifier.align(Alignment.BottomCenter)
        when {
            rule.newBelow -> NewMessagesPill(onClick = scroll::jumpedToLatest, modifier = toBottom)
            rule.showsJump(atBottom = !offBottom) -> JumpToLatestButton(scroll::jumpedToLatest, toBottom)
        }
    }
}

/**
 * The chat's [rows] as items of the list, [count] of them, each drawn by [row].
 *
 * The list keeps items that left the screen for reuse, and each one keeps the lambdas it was drawn from until it is
 * used again. These read the rows through [rows], which always holds the newest list, so a list that "Load older",
 * "Load newer" or a fold replaced is not kept alive by them (ADR 0023). For the same reason [row] must not hold a list
 * of rows, or the state they came in.
 */
internal fun LazyListScope.chatRows(
    rows: State<List<TimelineRow>>,
    count: Int,
    row: @Composable (TimelineRow) -> Unit,
) {
    items(count, key = { rows.value[it].listKey }, contentType = { rows.value[it].contentType }) { index ->
        row(rows.value[index])
    }
}

/** One row of the chat list: a run of steps as one card, or a single item. */
@Composable
private fun TimelineRowItem(
    row: TimelineRow,
    pinnedId: String?,
    answering: Set<String>,
    pinnedAnsweredBelow: Boolean,
    actions: SessionActions,
    scroll: TimelineScroll,
) {
    when (row) {
        is TimelineRow.Steps -> {
            StepsCard(row.key, row.tools, actions.onShowChange)
        }

        is TimelineRow.Single -> {
            val answerBelow = answersBelow(pinnedAnsweredBelow, row.item, pinnedId)
            TimelineEntry(row.item, answering, answerBelow, actions) { threadId ->
                // Opening or folding history is not new content: the list stays where you are.
                scroll.userSettled(atBottom = false)
                actions.onToggleEarlierConversation(threadId)
            }
        }
    }
}

@Composable
private fun TimelineEntry(
    item: TimelineItem,
    answering: Set<String>,
    answerBelow: Boolean,
    actions: SessionActions,
    onToggleEarlier: (threadId: String) -> Unit,
) {
    when (item) {
        is TimelineItem.Message -> {
            MessageItem(item)
        }

        is TimelineItem.Tool -> {
            var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
            ToolCard(
                tool = item,
                expanded = expanded,
                onToggle = { expanded = !expanded },
                answering = item.approval?.id in answering,
                onAnswer = { optionId -> item.approval?.let { actions.onApprove(it.id, optionId) } },
                onAnswerQuestions = { answers -> item.approval?.let { actions.onAnswerQuestions(it.id, answers) } },
                answerBelow = answerBelow,
                onShowChange = actions.onShowChange,
            )
        }

        is TimelineItem.Notice -> {
            NoticeLine(
                item,
                onOpenTerminal = actions.openTerminal(),
                onOpenSignIn = actions.onOpenSignIn,
                onOpenPreview = actions.onOpenPreview,
            )
        }

        is TimelineItem.PortOpened -> {
            PortOpenedCard(item, onOpen = actions.onOpenPort)
        }

        is TimelineItem.EarlierConversation -> {
            EarlierConversationRow(
                item,
                onToggle = { onToggleEarlier(item.threadId) },
                onLoadOlder = { actions.onLoadEarlierPage(item.threadId, EarlierPage.OLDER) },
            )
        }

        is TimelineItem.EarlierNewer -> {
            EarlierNewerRow(item, onLoadNewer = { actions.onLoadEarlierPage(item.threadId, EarlierPage.NEWER) })
        }
    }
}

@Composable
private fun JumpToLatestButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = RafiqTheme.spacing
    SmallFloatingActionButton(
        onClick = onClick,
        modifier = modifier.padding(spacing.small).heightIn(min = spacing.minTouchTarget),
        containerColor = RafiqTheme.colors.border,
        contentColor = RafiqTheme.colors.text,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_arrow_down),
            contentDescription = stringResource(R.string.jump_to_latest),
            modifier = Modifier.size(spacing.icon),
        )
    }
}

/** Shown instead of [JumpToLatestButton] when messages arrived below while you read higher up. */
@Composable
internal fun NewMessagesPill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spacing = RafiqTheme.spacing
    Surface(
        onClick = onClick,
        modifier = modifier.padding(spacing.small).heightIn(min = spacing.minTouchTarget),
        shape = RafiqTheme.shapes.pill,
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = spacing.medium, vertical = spacing.smallMedium),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.small),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_arrow_down),
                contentDescription = null,
                modifier = Modifier.size(spacing.icon),
            )
            Text(text = stringResource(R.string.new_messages), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Preview(name = "New messages pill", widthDp = 360)
@Composable
private fun NewMessagesPillPreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                NewMessagesPill(onClick = {})
            }
        }
    }
}

/**
 * Tells [onChange] whether the row at [index], the tool card carrying the pinned approval, is mostly on screen: at
 * least half of it, or half the viewport for a card taller than that. -1 for none.
 */
@Composable
private fun ReportPinnedCard(
    listState: LazyListState,
    index: Int,
    onChange: (Boolean) -> Unit,
) {
    val latestOnChange by rememberUpdatedState(onChange)
    LaunchedEffect(listState, index) {
        snapshotFlow {
            val layout = listState.layoutInfo
            val card = layout.visibleItemsInfo.firstOrNull { it.index == index } ?: return@snapshotFlow false
            val shown =
                minOf(card.offset + card.size, layout.viewportEndOffset) -
                    maxOf(card.offset, layout.viewportStartOffset)
            val viewport = layout.viewportEndOffset - layout.viewportStartOffset
            shown * 2 >= minOf(card.size, viewport)
        }.distinctUntilChanged()
            .collect { latestOnChange(it) }
    }
}

/**
 * Whether [item]'s card leaves its options to the bottom pane: only the card of the pinned approval
 * [pinnedId], and only while the bottom pane shows it. Older open approvals keep their buttons.
 */
internal fun answersBelow(
    pinnedAnsweredBelow: Boolean,
    item: TimelineItem,
    pinnedId: String?,
): Boolean = pinnedAnsweredBelow && pinnedId != null && (item as? TimelineItem.Tool)?.approval?.id == pinnedId

/** Switches the session to Terminal, or null when this screen offers no Terminal. */
private fun SessionActions.openTerminal(): (() -> Unit)? = viewToggle?.let { toggle -> { toggle.onSelect(true) } }
