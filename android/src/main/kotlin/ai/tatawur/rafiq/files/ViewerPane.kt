package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.protocol.api.MAX_FILE_BYTES
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow

/**
 * The change or file being read: its name and path, then the patch or the text.
 *
 * @param showClose shows a close button. The single column closes the viewer with the screen's back
 *   button instead, so it leaves this off.
 */
@Composable
internal fun ViewerPane(
    viewer: Viewer,
    wrap: Boolean,
    actions: ProjectActions,
    modifier: Modifier = Modifier,
    showClose: Boolean = false,
) {
    val lines =
        remember(viewer) {
            when (viewer) {
                is Viewer.Change -> {
                    ((viewer.body as? Loadable.Ready)?.value as? ChangeBody.Patch)?.let { patchCodeLines(it.lines) }
                }

                is Viewer.File -> {
                    ((viewer.body as? Loadable.Ready)?.value as? FileBody.Text)?.let { textCodeLines(it.lines) }
                }
            }
        }
    Column(modifier = modifier.fillMaxSize()) {
        ViewerHeader(viewer, wrap, lines?.isNotEmpty() == true, actions, showClose)
        HorizontalDivider(color = RafiqTheme.colors.border, thickness = RafiqTheme.spacing.hairline)
        when (viewer) {
            is Viewer.Change -> ChangeBodyView(viewer, lines, wrap, actions)
            is Viewer.File -> FileBodyView(viewer, lines, wrap, actions)
        }
    }
}

@Composable
private fun ViewerHeader(
    viewer: Viewer,
    wrap: Boolean,
    hasLines: Boolean,
    actions: ProjectActions,
    showClose: Boolean,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = spacing.medium, end = spacing.xSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.small),
    ) {
        Column(modifier = Modifier.weight(1f).padding(vertical = spacing.small)) {
            Text(
                text = nameOf(viewer.path),
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = plexMono),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            Text(
                text = viewer.path,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = plexMono),
                color = colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
            )
        }
        (viewer as? Viewer.Change)?.file?.let { ChangeCounts(it) }
        if (hasLines) {
            IconToggleButton(checked = wrap, onCheckedChange = actions.onWrap) {
                Icon(
                    painter = painterResource(R.drawable.ic_wrap),
                    contentDescription =
                        stringResource(if (wrap) R.string.files_wrap_off else R.string.files_wrap_on),
                    modifier = Modifier.size(spacing.icon),
                    tint = if (wrap) colors.accent else colors.textMuted,
                )
            }
        }
        if (showClose) {
            IconButton(onClick = actions.onCloseViewer) {
                Icon(
                    painter = painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.files_close),
                    modifier = Modifier.size(spacing.icon),
                    tint = colors.text,
                )
            }
        }
    }
}

@Composable
private fun ChangeBodyView(
    viewer: Viewer.Change,
    lines: List<CodeLine>?,
    wrap: Boolean,
    actions: ProjectActions,
) {
    when (val body = viewer.body) {
        Loadable.Loading -> {
            ListNote(stringResource(R.string.changes_loading))
        }

        is Loadable.Failed -> {
            ProblemNote(body.problem, actions.onRetryViewer)
        }

        is Loadable.Ready -> {
            when (val change = body.value) {
                is ChangeBody.Patch -> {
                    if (lines.isNullOrEmpty()) {
                        ListNote(stringResource(R.string.change_no_lines))
                    } else {
                        CodeLines(lines, wrap, header = { codeNotes(lines, wrap, change.truncated, null) })
                    }
                }

                ChangeBody.Binary -> {
                    ListNote(stringResource(R.string.change_binary_body))
                }

                ChangeBody.Withheld -> {
                    ListNote(stringResource(R.string.change_withheld_body))
                }

                is ChangeBody.Unchanged -> {
                    Column(modifier = Modifier.padding(RafiqTheme.spacing.medium)) {
                        BodyText(stringResource(R.string.change_unchanged_body))
                        if (change.canOpen) {
                            OutlinedButton(onClick = { actions.onOpenFile(viewer.path) }) {
                                Text(stringResource(R.string.change_open_file))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileBodyView(
    viewer: Viewer.File,
    lines: List<CodeLine>?,
    wrap: Boolean,
    actions: ProjectActions,
) {
    val context = LocalContext.current
    when (val body = viewer.body) {
        Loadable.Loading -> {
            ListNote(stringResource(R.string.file_loading))
        }

        is Loadable.Failed -> {
            ProblemNote(body.problem, actions.onRetryViewer)
        }

        is Loadable.Ready -> {
            when (val file = body.value) {
                is FileBody.Text -> {
                    FileTextView(file, lines, wrap)
                }

                is FileBody.Binary -> {
                    ListNote(
                        stringResource(R.string.file_binary, Formatter.formatShortFileSize(context, file.sizeBytes)),
                    )
                }

                FileBody.Withheld -> {
                    ListNote(stringResource(R.string.file_withheld))
                }
            }
        }
    }
}

@Composable
private fun FileTextView(
    file: FileBody.Text,
    lines: List<CodeLine>?,
    wrap: Boolean,
) {
    if (lines.isNullOrEmpty()) {
        ListNote(stringResource(R.string.file_empty))
        return
    }
    val context = LocalContext.current
    val cut =
        if (file.truncated) {
            stringResource(
                R.string.file_truncated,
                Formatter.formatShortFileSize(context, MAX_SHOWN_BYTES),
                Formatter.formatShortFileSize(context, file.sizeBytes),
            )
        } else {
            null
        }
    CodeLines(lines, wrap, header = { codeNotes(lines, wrap, false, cut) })
}

/** Notes above the lines: a cut patch or file, and lines cut while they scroll sideways. */
private fun LazyListScope.codeNotes(
    lines: List<CodeLine>,
    wrap: Boolean,
    patchTruncated: Boolean,
    fileTruncated: String?,
) {
    if (patchTruncated) item(key = "patch-truncated") { InlineNote(stringResource(R.string.change_patch_truncated)) }
    fileTruncated?.let { item(key = "file-truncated") { InlineNote(it) } }
    if (!wrap && hasCutLines(lines)) {
        item(key = "lines-cut") { InlineNote(stringResource(R.string.files_long_lines_cut)) }
    }
}

// What GET /files/content sends at most, for the "Showing the first ..." note.
private const val MAX_SHOWN_BYTES = MAX_FILE_BYTES.toLong()
