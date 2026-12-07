package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.GitDiff
import ai.tatawur.rafiq.protocol.api.MAX_DIFF_FILES
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow

private val SCOPES = listOf(DiffScope.HEAD, DiffScope.STAGED, DiffScope.UNSTAGED)

/** The Changes list: the scope switch, then each changed file and each file git does not track yet. */
@Composable
internal fun ChangesList(
    changes: ChangesState,
    actions: ProjectActions,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        ScopeSwitch(changes.scope, actions.onScope)
        when (val diff = changes.diff) {
            Loadable.Loading -> ListNote(stringResource(R.string.changes_loading))
            is Loadable.Failed -> ProblemNote(diff, actions.onRetryChanges, actions.onPairAgain)
            is Loadable.Ready -> ChangedFiles(diff.value, actions, listState)
        }
    }
}

@Composable
private fun ScopeSwitch(
    selected: DiffScope,
    onScope: (DiffScope) -> Unit,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = spacing.medium),
        horizontalArrangement = Arrangement.spacedBy(spacing.small),
    ) {
        for (scope in SCOPES) {
            FilterChip(
                selected = scope == selected,
                onClick = { onScope(scope) },
                label = { Text(stringResource(scopeLabel(scope)), maxLines = 1) },
                modifier = Modifier.heightIn(min = spacing.minTouchTarget),
                shape = RafiqTheme.shapes.pill,
                colors =
                    FilterChipDefaults.filterChipColors(
                        labelColor = colors.textSecondary,
                        selectedContainerColor = colors.text,
                        selectedLabelColor = colors.ground,
                    ),
            )
        }
    }
}

@Composable
private fun ChangedFiles(
    diff: GitDiff,
    actions: ProjectActions,
    listState: LazyListState,
) {
    if (diff.files.isEmpty() && diff.untracked.isEmpty()) {
        ListNote(stringResource(nothingChanged(diff.scope)))
        return
    }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        items(diff.files, key = { "c:" + it.path }) { file -> ChangedFileRow(file) { actions.onOpenChange(file) } }
        if (diff.filesTruncated) {
            item(
                key = "files-truncated",
            ) { InlineNote(pluralStringResource(R.plurals.changes_files_truncated, MAX_DIFF_FILES, MAX_DIFF_FILES)) }
        }
        if (diff.untracked.isNotEmpty()) {
            item(key = "untracked") { SectionLabel(stringResource(R.string.changes_untracked)) }
            items(diff.untracked, key = { "u:$it" }) { path -> UntrackedRow(path) { actions.onOpenFile(path) } }
        }
        if (diff.untrackedTruncated) {
            item(key = "untracked-truncated") {
                InlineNote(pluralStringResource(R.plurals.changes_untracked_truncated, MAX_DIFF_FILES, MAX_DIFF_FILES))
            }
        }
    }
}

/** A changed file: how it changed, its path, and its line counts or why it has none. */
@Composable
private fun ChangedFileRow(
    file: DiffFile,
    onOpen: () -> Unit,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    Column {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = spacing.minTouchTarget)
                    .clickable(role = Role.Button, onClick = onOpen)
                    .padding(horizontal = spacing.medium, vertical = spacing.small),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.smallMedium),
        ) {
            Text(
                text = stringResource(changeLabel(file.change)),
                style = MaterialTheme.typography.labelSmall,
                color = colors.textMuted,
            )
            Column(modifier = Modifier.weight(1f)) {
                PathText(file.path)
                file.oldPath?.let {
                    Text(
                        text = stringResource(R.string.change_renamed_from, it),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.StartEllipsis,
                    )
                }
            }
            ChangeCounts(file)
        }
        HorizontalDivider(color = colors.border, thickness = spacing.hairline)
    }
}

/** `+3 −1`, or Binary, or Hidden for a file whose name marks it as holding secrets. */
@Composable
internal fun ChangeCounts(file: DiffFile) {
    val colors = RafiqTheme.colors
    val style = MaterialTheme.typography.labelSmall
    val added = file.additions
    val removed = file.deletions
    when {
        file.withheld -> {
            Text(stringResource(R.string.change_withheld), style = style, color = colors.needsYou)
        }

        file.binary -> {
            Text(stringResource(R.string.change_binary), style = style, color = colors.textMuted)
        }

        added != null && removed != null -> {
            val description =
                stringResource(
                    R.string.change_counts_description,
                    pluralStringResource(R.plurals.change_lines_added, added, added),
                    pluralStringResource(R.plurals.change_lines_removed, removed, removed),
                )
            Row(
                modifier = Modifier.clearAndSetSemantics { contentDescription = description },
                horizontalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.xSmall),
            ) {
                Text("+$added", style = style, color = colors.accent)
                Text("−$removed", style = style, color = colors.deletion)
            }
        }
    }
}

@Composable
private fun UntrackedRow(
    path: String,
    onOpen: () -> Unit,
) {
    val spacing = RafiqTheme.spacing
    Column {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = spacing.minTouchTarget)
                    .clickable(role = Role.Button, onClick = onOpen)
                    .padding(horizontal = spacing.medium, vertical = spacing.small),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.smallMedium),
        ) {
            Text(
                text = stringResource(R.string.change_untracked),
                style = MaterialTheme.typography.labelSmall,
                color = RafiqTheme.colors.accent,
            )
            PathText(path, Modifier.weight(1f))
        }
        HorizontalDivider(color = RafiqTheme.colors.border, thickness = spacing.hairline)
    }
}

/** A path in monospace on one line. A long one loses its start, so the file's name stays readable. */
@Composable
internal fun PathText(
    path: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = path,
        modifier = modifier,
        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = plexMono),
        color = RafiqTheme.colors.text,
        maxLines = 1,
        overflow = TextOverflow.StartEllipsis,
    )
}
