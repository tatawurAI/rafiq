package ai.tatawur.rafiq.terminal

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.terminal.MirroredWindow
import ai.tatawur.rafiq.client.terminal.ScrollbackState
import ai.tatawur.rafiq.client.terminal.TerminalPort
import ai.tatawur.rafiq.client.terminal.TerminalStatus
import ai.tatawur.rafiq.client.terminal.viewportCells
import ai.tatawur.rafiq.protocol.api.TerminalHistory
import ai.tatawur.rafiq.ui.components.SecureWindow
import ai.tatawur.rafiq.ui.fold.FoldSplit
import ai.tatawur.rafiq.ui.fold.Hinge
import ai.tatawur.rafiq.ui.fold.previewHalfFoldHinge
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.TextPaint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.VTermKey
import kotlin.math.abs
import kotlin.math.ceil

private val TERMINAL_FONT = 12.sp

// The emulator shrinks its font to show the pane's real size while it is larger than the viewport.
private val MIN_FORCED_FONT = 4.sp

/**
 * The Terminal view of a tmux-backed session. The socket is open only while this is composed and
 * the app is started, so leaving Terminal for any reason closes it, and the bridge detaches its
 * view client so the desk gets its size back. Screenshots and the recents thumbnail are blocked
 * while it shows.
 *
 * A swipe in the pane reads the pane's history into an overlay, or scrolls a full-screen program,
 * and the window label opens a picker of the session's windows. Neither touches the desk.
 *
 * @param history reads the history of the pane in a tmux window, for the overlay.
 * @param header the session header with the Chat and Terminal toggle, given the mirrored window and
 *   what tapping its label does.
 */
@Composable
fun TerminalRoute(
    port: TerminalPort,
    sessionId: String,
    hinge: Hinge?,
    history: suspend (window: Int?) -> CommandResult<TerminalHistory>,
    header: @Composable (MirroredWindow?, onPickWindow: () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val colors = RafiqTheme.colors
    val scope = rememberCoroutineScope()
    val latestHistory by rememberUpdatedState(history)
    val controller =
        remember(sessionId) {
            TerminalController(port, sessionId, colors.text, colors.hinge, scope, { latestHistory(it) }) {
                view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            }
        }
    DisposableEffect(controller) { onDispose { controller.close() } }
    var attempt by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(controller, attempt, lifecycle) { holdWhileStarted(lifecycle) { controller.run() } }
    GuardWindow()

    val typeface = remember { ResourcesCompat.getFont(context, R.font.plex_mono_regular) ?: Typeface.MONOSPACE }
    // What you asked for: a tap on the pane or the keyboard key. The keyboard's own reports only ever turn it off,
    // and only once it has stayed hidden (see [settledHides]), so a keyboard that flickers while it hands over
    // from Chat cannot toggle this back and forth.
    var keyboard by remember { mutableStateOf(false) }
    val imeShown = remember { MutableStateFlow(false) }
    LaunchedEffect(imeShown) { imeShown.settledHides(IME_SETTLE).collect { keyboard = false } }
    val status by controller.status.collectAsStateWithLifecycle()
    val window by controller.window.collectAsStateWithLifecycle()
    val paste = { controller.paste(clipboardText(context)) }

    TerminalLayout(
        hinge = hinge,
        header = { header(window, controller::openWindowPicker) },
        status = status,
        onRetry = { attempt++ },
        pane = { modifier ->
            TerminalPane(controller, typeface, keyboard, { keyboard = true }, { imeShown.value = it }, paste, modifier)
        },
        keyRow = {
            KeyRow(
                ctrlArmed = controller.modifiers.ctrl,
                altArmed = controller.modifiers.alt,
                onKey = controller::key,
                onToggleCtrl = { controller.modifiers.ctrl = !controller.modifiers.ctrl },
                onToggleAlt = { controller.modifiers.alt = !controller.modifiers.alt },
                onPaste = paste,
                onToggleKeyboard = { keyboard = !keyboard },
            )
        },
        notice = {
            PasteNotice(controller)
            ServerNotice(controller)
        },
    )
    PendingLink(controller)
    WindowPickerDialog(controller)
}

/** A notice from your server, such as the window you watched closing, until you dismiss it. */
@Composable
private fun ServerNotice(controller: TerminalController) {
    val notice by controller.notice.collectAsStateWithLifecycle()
    notice?.let { NoticeStrip(it, controller::dismissNotice) }
}

/** Says a paste was refused for its length, until you dismiss it. */
@Composable
private fun PasteNotice(controller: TerminalController) {
    val refused by controller.pasteRefused.collectAsStateWithLifecycle()
    if (!refused) return
    val spacing = RafiqTheme.spacing
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(RafiqTheme.colors.surface)
                .padding(horizontal = spacing.medium, vertical = spacing.xSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.terminal_paste_too_long),
            style = MaterialTheme.typography.bodySmall,
            color = RafiqTheme.colors.textSecondary,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = controller::dismissPasteNotice,
            modifier = Modifier.heightIn(min = spacing.minTouchTarget),
        ) {
            Text(stringResource(R.string.feedback_dismiss))
        }
    }
}

/** The confirmation for a link you tapped in the pane, while one waits. */
@Composable
private fun PendingLink(controller: TerminalController) {
    val context = LocalContext.current
    val target by controller.pendingLink.collectAsStateWithLifecycle()
    target?.let { url ->
        LinkConfirmation(
            target = url,
            onOpen = {
                controller.dismissLink()
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            },
            onDismiss = controller::dismissLink,
        )
    }
}

/** The clipboard's first item as text, or nothing. */
private fun clipboardText(context: Context): String {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }
    return clip
        ?.getItemAt(0)
        ?.coerceToText(context)
        ?.toString()
        .orEmpty()
}

/** Blocks screenshots while Terminal shows, and the pinch gesture with it. */
@Composable
private fun GuardWindow() {
    SecureWindow()
    DisposableEffect(Unit) {
        MultiTouchGate.active = true
        onDispose { MultiTouchGate.active = false }
    }
}

/**
 * The emulator, sized so its grid is always the pane's real size. The grid the phone would like is
 * worked out the way the emulator does it (whole cells of the font's "M" advance and line height)
 * and goes up as the viewport. While the pane has another size, for example because the desk took
 * it back, the emulator is forced to the pane's size and shrinks its font to fit.
 */
@Composable
private fun TerminalPane(
    controller: TerminalController,
    typeface: Typeface,
    keyboard: Boolean,
    onTap: () -> Unit,
    onImeVisible: (Boolean) -> Unit,
    onPaste: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val pane by controller.paneSize.collectAsStateWithLifecycle()
    BoxWithConstraints(modifier = modifier.background(RafiqTheme.colors.hinge)) {
        val fontPx = with(density) { TERMINAL_FONT.toPx() }
        val cell =
            remember(typeface, fontPx) {
                val paint =
                    TextPaint().apply {
                        this.typeface = typeface
                        textSize = fontPx
                        isAntiAlias = true
                    }
                paint.measureText("M") to ceil(paint.fontMetrics.descent - paint.fontMetrics.ascent)
            }
        val desired = viewportCells(constraints.maxWidth, constraints.maxHeight, cell.first, cell.second)
        LaunchedEffect(desired) { controller.onViewport(desired) }
        // The emulator's forced size is rows, then columns.
        val forced = pane?.takeIf { it != desired }?.let { it.rows to it.cols }
        val stepPx = cell.second * ROWS_PER_SCROLL_STEP
        val scrollback = controller.scrollback
        Terminal(
            terminalEmulator = controller.emulator,
            modifier =
                Modifier.fillMaxSize().scrollSwipes(stepPx, scrollback::gestureStarted, scrollback::step),
            typeface = typeface,
            initialFontSize = TERMINAL_FONT,
            minFontSize = MIN_FORCED_FONT,
            maxFontSize = TERMINAL_FONT,
            backgroundColor = RafiqTheme.colors.hinge,
            foregroundColor = RafiqTheme.colors.text,
            keyboardEnabled = true,
            showSoftKeyboard = keyboard,
            onTerminalTap = onTap,
            onImeVisibilityChanged = onImeVisible,
            forcedSize = forced,
            modifierManager = controller.modifiers,
            onHyperlinkClick = controller::onLinkTapped,
            onPasteRequest = onPaste,
        )
        HistoryOverlay(controller)
    }
}
