package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.SessionScreenState
import ai.tatawur.rafiq.client.ThreadTab
import ai.tatawur.rafiq.client.TimelineItem
import ai.tatawur.rafiq.client.terminal.MirroredWindow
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
import ai.tatawur.rafiq.ui.components.sessionStatusLabel
import ai.tatawur.rafiq.ui.fold.FoldSplit
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch

/**
 * Below the hinge: the thread tabs, the pinned approval at full size and the session's open ports,
 * scrolling if they run long, or the quick replies when nothing waits, then the composer on the
 * bottom edge. The tabs sit
 * here rather than above the hinge so that every control is in the half you touch. On a short
 * pane the approval keeps room for its request and first row of buttons, and the tabs step
 * aside (see [bottomPaneRows]).
 *
 * While you type it holds only the feedback line and the composer, at their natural height, so
 * [FoldSplit] can give the pane exactly that much above the keyboard.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SessionBottomPane(
    state: SessionUiState,
    actions: SessionActions,
    dictation: DictationControl?,
) {
    val spacing = RafiqTheme.spacing
    val imeVisible = WindowInsets.isImeVisible
    BoxWithConstraints(
        modifier = Modifier.fillMaxWidth().then(if (imeVisible) Modifier else Modifier.fillMaxHeight()),
    ) {
        val rows =
            if (imeVisible || !constraints.hasBoundedHeight) {
                BottomPaneRows(tabs = false, quickReplies = false)
            } else {
                with(LocalDensity.current) {
                    bottomPaneRows(
                        paneHeightPx = constraints.maxHeight,
                        heights =
                            BottomPaneHeights(
                                fixedPx = (spacing.small * 3 + spacing.composerHeight).roundToPx(),
                                approvalMinPx = approvalMinHeight().roundToPx(),
                                tabsPx = (TAB_ROW_HEIGHT + spacing.hairline).roundToPx(),
                            ),
                        hasApproval = state.pinned != null,
                        wantsTabs = state.wantsTabs,
                    )
                }
            }
        Column(modifier = Modifier.fillMaxWidth().then(if (imeVisible) Modifier else Modifier.fillMaxHeight())) {
            if (rows.tabs) {
                SessionThreadTabs(state, actions)
                HorizontalDivider(color = RafiqTheme.colors.border, thickness = spacing.hairline)
            }
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .then(if (imeVisible) Modifier else Modifier.weight(1f))
                        .padding(horizontal = spacing.medium, vertical = spacing.small),
                verticalArrangement = Arrangement.spacedBy(spacing.small),
            ) {
                FeedbackBar(state.feedback, actions.onDismissFeedback)
                if (!imeVisible) {
                    PaneControls(state, actions, Modifier.weight(1f))
                }
                SessionComposer(state, actions, dictation, showQuickReplies = rows.quickReplies)
            }
        }
    }
}

/** The pinned approval at full size, then the session's open ports, scrolling if they run long. */
@Composable
private fun PaneControls(
    state: SessionUiState,
    actions: SessionActions,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small),
    ) {
        val pinned = state.pinned
        if (pinned != null) {
            PinnedApprovalFull(
                approval = pinned,
                answering = pinned.id in state.answering,
                onAnswer = { optionId -> actions.onApprove(pinned.id, optionId) },
                onAnswerQuestions = { answers -> actions.onAnswerQuestions(pinned.id, answers) },
                onJump = pinned.threadId?.let { { actions.onJump(pinned) } },
            )
        }
        OpenPortsList(state.screen.openPorts, actions.onOpenPort)
    }
}

/**
 * The least height that shows a pinned approval's request line and its first row of buttons: the
 * card's padding, the line at touch height (it opens the step) and one row of full-size buttons.
 */
@Composable
private fun approvalMinHeight(): Dp {
    val spacing = RafiqTheme.spacing
    return spacing.smallMedium * 2 + spacing.small + spacing.minTouchTarget + spacing.largeTouchTarget
}

// Material's tab row keeps a 48dp minimum touch height.
private val TAB_ROW_HEIGHT = 48.dp

/** The row of thread tabs for this session, with its "earlier" tab when some are left out. */
@Composable
private fun SessionThreadTabs(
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

/** A session with more than one thread shows the tab row, even when all but one wait behind "earlier". */
private val SessionUiState.wantsTabs: Boolean
    get() = screen.threads.size > 1

/**
 * The header, tabs, connection banner, open ports and timeline, taking whatever height is left.
 *
 * @param showTabs false when the thread tabs show elsewhere, as below the hinge in Flex Mode.
 * @param showPorts false when the open ports show elsewhere, as below the hinge in Flex Mode. The cover
 *   screen never shows them: it has no room, and a preview is no use at that size.
 */
@Composable
internal fun ColumnScope.TimelinePane(
    state: SessionUiState,
    actions: SessionActions,
    compact: Boolean,
    scroll: TimelineScroll,
    pinnedAnsweredBelow: Boolean,
    showTabs: Boolean = true,
    showPorts: Boolean = true,
    onPinnedCardOnScreen: (Boolean) -> Unit,
) {
    SessionHeader(state, actions)
    if (showTabs && state.wantsTabs) SessionThreadTabs(state, actions)
    val working = state.screen.workingSubagents
    if (working.isNotEmpty() && state.selectedThread?.kind == ThreadKind.MAIN) {
        SubagentsWorkingLine(working.size, onOpen = { actions.onSelectThread(working.first().id) })
    }
    HorizontalDivider(color = RafiqTheme.colors.border, thickness = RafiqTheme.spacing.hairline)
    ConnectionBanner(state.connection, onPairAgain = actions.onPairAgain)
    val openHooks = actions.onOpenHooks
    if (state.offerHooks && openHooks != null) HooksOffer(onReview = openHooks, onDismiss = actions.onDismissHooksOffer)
    if (showPorts && !compact) {
        val spacing = RafiqTheme.spacing
        OpenPortsList(
            state.screen.openPorts,
            actions.onOpenPort,
            Modifier.padding(horizontal = spacing.medium, vertical = spacing.xSmall),
        )
    }
    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
        val threadId = state.selectedThread?.id
        if (!state.isLoaded) {
            LaunchedEffect(Unit) { onPinnedCardOnScreen(false) }
            CenteredNote(stringResource(R.string.session_loading))
        } else if (state.timeline.isEmpty() && state.echoes.isEmpty() && state.progress == null) {
            LaunchedEffect(Unit) { onPinnedCardOnScreen(false) }
            CenteredNote(stringResource(R.string.thread_empty))
        } else {
            // A list per thread, so each tab opens at its latest item.
            key(threadId) { Timeline(state, actions, compact, scroll, pinnedAnsweredBelow, onPinnedCardOnScreen) }
        }
    }
}

/**
 * The composer for this session. Quick replies show only while no approval waits, so "Yes, go
 * ahead" can never be mistaken for an answer to it.
 */
@Composable
internal fun SessionComposer(
    state: SessionUiState,
    actions: SessionActions,
    dictation: DictationControl?,
    showQuickReplies: Boolean,
) {
    state.refusal?.let { RefusalLine(it, actions.onDismissRefusal, actions.onOpenHooks) }
    val images = actions.images?.let { rememberImageControl(it.onAttach, it.onRemove) }
    Composer(
        state =
            ComposerState(
                draft = state.draft,
                target =
                    state.screen.session
                        ?.title
                        .orEmpty(),
                canPrompt = state.canPrompt,
                canSend = state.canSend,
                canStop = state.canStopMain,
                draftVersion = state.draftVersion,
                attachment = state.attachment,
                preparingImage = state.preparingImage,
            ),
        onDraftChange = actions.onDraftChange,
        onSend = actions.onSend,
        quickReplies = defaultQuickReplies(),
        onQuickReply = actions.onQuickReply,
        dictation = dictation,
        showQuickReplies = showQuickReplies && state.screen.openApprovals.isEmpty(),
        images = images,
    )
}

@Composable
internal fun SessionHeader(
    state: SessionUiState,
    actions: SessionActions,
    windowLabel: String? = null,
    onWindowLabelClick: (() -> Unit)? = null,
) {
    val spacing = RafiqTheme.spacing
    val thread = state.selectedThread
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.xSmall, vertical = spacing.xSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.xSmall),
    ) {
        IconButton(onClick = actions.onBack) {
            Icon(
                painter = painterResource(R.drawable.ic_back),
                contentDescription = stringResource(R.string.back),
                modifier = Modifier.size(spacing.icon),
                tint = RafiqTheme.colors.text,
            )
        }
        HeaderTitle(state, windowLabel, Modifier.weight(1f), onWindowLabelClick, actions.onSetMode)
        actions.viewToggle?.let { ChatTerminalToggle(it) }
        val canStop = actions.viewToggle?.terminal != true && thread != null && thread.status == AgentState.WORKING
        SessionMenu(
            items = sessionMenuItems(canStop, actions.onOpenFiles != null, actions.onOpenHooks != null),
            onSelect = { item ->
                when (item) {
                    SessionMenuItem.STOP_THREAD -> thread?.let { actions.onCancel(it.id) }
                    SessionMenuItem.FILES -> actions.onOpenFiles?.invoke()
                    SessionMenuItem.HOOKS -> actions.onOpenHooks?.invoke()
                }
            },
        )
    }
}

/**
 * The session's title, the mirrored window when Terminal shows, and the agent, status and permission mode.
 * Tapping the window label opens the window picker.
 */
@Composable
private fun HeaderTitle(
    state: SessionUiState,
    windowLabel: String?,
    modifier: Modifier = Modifier,
    onWindowLabelClick: (() -> Unit)? = null,
    onSetMode: (String) -> Unit = {},
) {
    val spacing = RafiqTheme.spacing
    val session = state.screen.session
    Column(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.small),
        ) {
            Text(
                text = session?.title.orEmpty(),
                style = MaterialTheme.typography.titleLarge,
                color = RafiqTheme.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            // Terminal mirrors one window, but the grant covers the whole session: say which.
            windowLabel?.let { MirroredWindowLabel(it, onWindowLabelClick) }
        }
        if (session != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.small),
            ) {
                StatusDot(session.status)
                val subtitle =
                    stringResource(
                        R.string.session_subtitle,
                        session.agent,
                        stringResource(sessionStatusLabel(session.status, state.mainHasMessages)),
                    )
                // A session the bridge runs over ACP offers its modes, so the label becomes a switcher.
                val switchable = session.availableModes.isNotEmpty()
                Text(
                    text =
                        session.permissionMode?.takeUnless { switchable }?.let { mode ->
                            stringResource(
                                R.string.session_subtitle,
                                subtitle,
                                stringResource(R.string.permission_mode, mode),
                            )
                        } ?: subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = RafiqTheme.colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (switchable) ModeSwitcher(session.permissionMode, session.availableModes, onSetMode)
            }
        }
    }
}

@Composable
private fun MirroredWindowLabel(
    label: String,
    onClick: (() -> Unit)?,
) {
    val picker = stringResource(R.string.terminal_windows_pick)
    Text(
        text = label,
        modifier =
            if (onClick != null) {
                Modifier
                    .heightIn(min = RafiqTheme.spacing.minTouchTarget)
                    .clickable(role = Role.Button, onClickLabel = picker, onClick = onClick)
                    .wrapContentHeight()
            } else {
                Modifier
            },
        style = MaterialTheme.typography.labelSmall,
        color = if (onClick != null) RafiqTheme.colors.accent else RafiqTheme.colors.textMuted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** "Window 1: build", or "Window 1" for a window with no name. */
@Composable
internal fun windowLabel(window: MirroredWindow): String =
    if (window.name.isEmpty()) {
        stringResource(R.string.terminal_window_unnamed, window.index)
    } else {
        stringResource(R.string.terminal_window, window.index, window.name)
    }

@Composable
internal fun CenteredNote(text: String) {
    Box(modifier = Modifier.fillMaxSize().padding(RafiqTheme.spacing.medium), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = RafiqTheme.colors.textMuted)
    }
}
