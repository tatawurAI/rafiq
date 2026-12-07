package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.protocol.api.FileKind
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import ai.tatawur.rafiq.ui.theme.plexMono
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow

/** The Files list: the breadcrumb trail, then the folder's entries, a page at a time. */
@Composable
internal fun FolderList(
    folder: FolderState,
    hasGit: Boolean,
    actions: ProjectActions,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        Breadcrumbs(folder.path, actions.onOpenFolder)
        if (!hasGit) InlineNote(stringResource(R.string.folder_not_git))
        when (val listing = folder.listing) {
            Loadable.Loading -> ListNote(stringResource(R.string.folder_loading))
            is Loadable.Failed -> ProblemNote(listing, actions.onRetryFolder, actions.onPairAgain)
            is Loadable.Ready -> Entries(listing.value, actions, listState)
        }
    }
}

/** The way back up: the project folder, then each folder down to the one listed. Tapping one lists it. */
@Composable
private fun Breadcrumbs(
    path: String,
    onOpenFolder: (String) -> Unit,
) {
    val spacing = RafiqTheme.spacing
    val crumbs = crumbsOf(path)
    val scroll = rememberScrollState()
    // The deepest folder is the one that matters, so the trail starts scrolled to its end.
    LaunchedEffect(path) { scroll.scrollTo(scroll.maxValue) }
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = spacing.small),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        crumbs.forEachIndexed { index, crumb ->
            if (index > 0) Text("/", color = RafiqTheme.colors.textMuted, style = MaterialTheme.typography.bodyMedium)
            val last = index == crumbs.lastIndex
            TextButton(
                onClick = { onOpenFolder(crumb.path) },
                enabled = !last,
                modifier = Modifier.heightIn(min = spacing.minTouchTarget),
            ) {
                Text(
                    text = crumb.name.ifEmpty { stringResource(R.string.files_project_folder) },
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = plexMono),
                    color = if (last) RafiqTheme.colors.text else RafiqTheme.colors.accent,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun Entries(
    page: FolderPage,
    actions: ProjectActions,
    listState: LazyListState,
) {
    if (page.entries.isEmpty() && page.nextCursor == null) {
        ListNote(stringResource(R.string.folder_empty))
        return
    }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        items(page.entries, key = { entryKey(it.name) }) { entry -> EntryRow(entry) { actions.onOpenEntry(entry) } }
        if (page.nextCursor != null) {
            item(key = MORE_KEY) { MoreRow(page.more, actions.onLoadMore, actions.onPairAgain) }
        }
        if (page.truncated && page.nextCursor == null) {
            item(key = TRUNCATED_KEY) { InlineNote(stringResource(R.string.folder_truncated)) }
        }
    }
}

/** The list key of the entry named [name]. Prefixed, so an entry named like a footer never clashes with it. */
internal fun entryKey(name: String): String = "e:$name"

/** Every key the folder list gives [page], in order: one per entry, then the footer, if any. */
internal fun folderListKeys(page: FolderPage): List<String> =
    page.entries.map { entryKey(it.name) } +
        listOfNotNull(
            MORE_KEY.takeIf { page.nextCursor != null },
            TRUNCATED_KEY.takeIf { page.truncated && page.nextCursor == null },
        )

private const val MORE_KEY = "more"
private const val TRUNCATED_KEY = "truncated"

/**
 * The row at the end of a folder with more pages. It asks for the next page as soon as it shows, and after
 * a failure says why and offers to try again.
 */
@Composable
private fun MoreRow(
    more: MorePage,
    onLoadMore: () -> Unit,
    onPairAgain: () -> Unit,
) {
    when (more) {
        MorePage.Idle -> {
            LaunchedEffect(Unit) { onLoadMore() }
            InlineNote(stringResource(R.string.folder_loading_more))
        }

        MorePage.Loading -> {
            InlineNote(stringResource(R.string.folder_loading_more))
        }

        is MorePage.Failed -> {
            ProblemNote(more.failure, onLoadMore, onPairAgain)
        }
    }
}

/** A folder entry: its kind, name, and its size or why it cannot be opened. */
@Composable
private fun EntryRow(
    entry: FileEntry,
    onOpen: () -> Unit,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    val opens = entry.kind == FileKind.FOLDER || entry.kind == FileKind.FILE
    Column {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = spacing.minTouchTarget)
                    .then(if (opens) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier)
                    .padding(horizontal = spacing.medium, vertical = spacing.small),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.smallMedium),
        ) {
            Icon(
                painter =
                    painterResource(
                        if (entry.kind ==
                            FileKind.FOLDER
                        ) {
                            R.drawable.ic_folder
                        } else {
                            R.drawable.ic_tool_read
                        },
                    ),
                contentDescription = null,
                modifier = Modifier.size(spacing.icon),
                tint = if (entry.kind == FileKind.FOLDER) colors.accent else colors.textMuted,
            )
            Text(
                text = entry.name,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = plexMono),
                color = if (opens) colors.text else colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            Text(
                text = entryDetail(entry),
                style = MaterialTheme.typography.labelSmall,
                color = if (entry.withheld) colors.needsYou else colors.textMuted,
                maxLines = 1,
            )
        }
        HorizontalDivider(color = colors.border, thickness = spacing.hairline)
    }
}

@Composable
private fun entryDetail(entry: FileEntry): String {
    val size = entry.sizeBytes?.let { Formatter.formatShortFileSize(LocalContext.current, it) }
    return when {
        entry.withheld -> stringResource(R.string.entry_withheld)
        entry.kind == FileKind.FOLDER && entry.link -> stringResource(R.string.entry_link)
        entry.kind == FileKind.FOLDER -> stringResource(R.string.entry_folder)
        entry.kind != FileKind.FILE -> stringResource(R.string.entry_other)
        size != null && entry.link -> stringResource(R.string.entry_size_and_link, size)
        else -> size.orEmpty()
    }
}
