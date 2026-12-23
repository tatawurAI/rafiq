package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.EarlierPage
import ai.tatawur.rafiq.client.SessionListItem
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
import ai.tatawur.rafiq.ui.components.AgentTag
import ai.tatawur.rafiq.ui.components.ConnectionBanner
import ai.tatawur.rafiq.ui.components.FeedbackBar
import ai.tatawur.rafiq.ui.components.StatusBadge
import ai.tatawur.rafiq.ui.components.StatusDot
import ai.tatawur.rafiq.ui.components.statusLabel
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch

/**
 * What the session view can ask its state holder to do. Previews pass the no-op defaults.
 *
 * @property viewToggle the Chat and Terminal toggle, or null when Terminal is not offered here.
 * @property onOpenHooks opens the hook setup for a session in tmux, or null for any other session.
 * @property onOpenFiles opens the session's files and changes, or null when the app offers none.
 * @property onShowChange opens the change to a file an edit card names, or null when the app offers none.
 * @property onOpenSignIn opens the sign-in browser for a sign-in card, or null where none can open.
 * @property onOpenPreview opens the preview browser for a preview card, or null where none can open.
 * @property onOpenPort asks your server for a preview of one of the session's open ports, from a port card.
 * @property onShowPreviews shows the Previews sheet, from the header's menu.
 * @property onShowEarlierTabs shows the thread tabs left out of the row, for the rest of this visit.
 * @property onToggleEarlierConversation opens or folds a thread's earlier conversation, by thread id.
 * @property onLoadEarlierPage reads a page of older or newer items into a thread's open earlier conversation.
 * @property onSetMode switches the permission mode, to one of the session's available modes.
 * @property images attaching an image to the next prompt, or null where the composer takes text only.
 */
@Immutable
data class SessionActions(
    val onBack: () -> Unit = {},
    val onSelectThread: (threadId: String) -> Unit = {},
    val onShowEarlierTabs: () -> Unit = {},
    val onToggleEarlierConversation: (threadId: String) -> Unit = {},
    val onLoadEarlierPage: (threadId: String, page: EarlierPage) -> Unit = { _, _ -> },
    val onDraftChange: (String) -> Unit = {},
    val onSend: () -> Unit = {},
    val onQuickReply: (QuickReply) -> Unit = {},
    val onCancel: (threadId: String) -> Unit = {},
    val onApprove: (approvalId: String, optionId: String) -> Unit = { _, _ -> },
    val onAnswerQuestions: (approvalId: String, answers: Map<String, String>) -> Unit = { _, _ -> },
    val onJump: (ApprovalCard) -> Unit = {},
    val onScrolledToKey: () -> Unit = {},
    val onDismissFeedback: () -> Unit = {},
    val onPairAgain: () -> Unit = {},
    val viewToggle: ViewToggle? = null,
    val onOpenHooks: (() -> Unit)? = null,
    val onOpenFiles: (() -> Unit)? = null,
    val onShowChange: ((path: String) -> Unit)? = null,
    val onOpenSignIn: ((authId: String) -> Unit)? = null,
    val onOpenPreview: ((previewId: String) -> Unit)? = null,
    val onOpenPort: (port: Int) -> Unit = {},
    val onShowPreviews: () -> Unit = {},
    val onDismissHooksOffer: () -> Unit = {},
    val onDismissRefusal: () -> Unit = {},
    val onSetMode: (modeId: String) -> Unit = {},
    val images: ImageActions? = null,
)

/**
 * What the Previews sheet can ask its state holder to do.
 *
 * @property onEdit you typed in the address field.
 * @property onGo Go on the address field, by its button or the keyboard's Go key.
 * @property onOpen Open on a port's row, as a port card's Open does: the preview opens at `/`.
 * @property onDismiss the sheet was swiped away or its scrim tapped. Nothing opens.
 */
@Immutable
class PreviewsSheetActions(
    val onEdit: (String) -> Unit = {},
    val onGo: () -> Unit = {},
    val onOpen: (port: Int) -> Unit = {},
    val onDismiss: () -> Unit = {},
)

/**
 * The Chat and Terminal toggle in the session header, for a session your server serves as a
 * terminal. Null hides it.
 *
 * @property terminal true while Terminal is the view showing.
 */
@Immutable
data class ViewToggle(
    val terminal: Boolean,
    val onSelect: (terminal: Boolean) -> Unit,
)

/** What the session list can ask its state holder or the navigation to do. */
@Immutable
data class SessionListActions(
    val onOpen: (sessionId: String) -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onNewSession: () -> Unit = {},
    val onFilter: (SessionFilter) -> Unit = {},
    val onApprove: (approvalId: String, optionId: String) -> Unit = { _, _ -> },
    val onDismissFeedback: () -> Unit = {},
    val onPairAgain: () -> Unit = {},
    val onRefresh: () -> Unit = {},
)

/** What the project folder part of "New session" can ask for. Previews pass the no-op defaults. */
@Immutable
data class ProjectPickerActions(
    val onChoose: (path: String) -> Unit = {},
    val onOpen: (path: String) -> Unit = {},
    val onOpenChild: (name: String) -> Unit = {},
    val onUp: () -> Unit = {},
    val onChooseBrowsed: () -> Unit = {},
    val onType: (String) -> Unit = {},
)

/** What the "New session" form can ask its state holder or the navigation to do. */
@Immutable
data class NewSessionActions(
    val onBack: () -> Unit = {},
    val onRetryAgents: () -> Unit = {},
    val onSelectAgent: (String) -> Unit = {},
    val onSelectMode: (modeId: String?) -> Unit = {},
    val project: ProjectPickerActions = ProjectPickerActions(),
    val onTitleChange: (String) -> Unit = {},
    val onCreate: () -> Unit = {},
    val onDismissFeedback: () -> Unit = {},
)

/**
 * Attaching an image to the next prompt.
 *
 * @property onAttach attaches the image at a content URI, picked or pasted, in place of any attached before.
 * @property onRemove takes the attached image off the next prompt.
 */
@Immutable
data class ImageActions(
    val onAttach: (uri: String) -> Unit,
    val onRemove: () -> Unit,
)
