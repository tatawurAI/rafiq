package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.ui.fold.FoldSplit
import ai.tatawur.rafiq.ui.fold.Hinge
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * The project screen, wired to its [ProjectViewModel]. Back steps out of the open file and up through
 * folders before it leaves the screen.
 *
 * @param hinge where the half-folded hinge crosses the window, or null for one column.
 */
@Composable
fun ProjectRoute(
    viewModel: ProjectViewModel,
    onBack: () -> Unit,
    onPairAgain: () -> Unit,
    hinge: Hinge?,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val model = viewModel.model
    // Long lines wrap on a phone by default: sideways scrolling hides the end of every changed line.
    var wrap by rememberSaveable { mutableStateOf(true) }
    val inside = state.viewer != null || (state.tab == ProjectTab.FILES && state.folder.path.isNotEmpty())
    BackHandler(enabled = inside) { model.back() }
    val actions =
        remember(model, onBack, onPairAgain) {
            ProjectActions(
                onBack = { if (!model.back()) onBack() },
                onTab = model::selectTab,
                onScope = model::setScope,
                onRetryChanges = model::reloadChanges,
                onOpenChange = model::openChange,
                onOpenFile = model::openFile,
                onOpenFolder = model::openFolder,
                onOpenEntry = model::openEntry,
                onLoadMore = model::loadMore,
                onRetryFolder = model::reloadFolder,
                onRetryViewer = model::retryViewer,
                onCloseViewer = model::closeViewer,
                onWrap = { wrap = it },
                onPairAgain = onPairAgain,
            )
        }
    val scroll = rememberProjectScroll(state.viewer, state.folder.path)
    ProjectScreen(state, actions, wrap, hinge = hinge, scroll = scroll)
}

/**
 * A session's project, read only: what changed by git and the project's folders, and one change or file
 * at a time.
 *
 * In one column the viewer takes the screen while it is open. Half folded, the viewer sits above the hinge
 * and the lists below it, so you read on the top half and pick the next file on the bottom half.
 *
 * @param wrap whether long lines wrap in the viewer, or scroll sideways.
 * @param scroll where the viewer and the lists are scrolled to, held by the caller so a fold keeps the place.
 */
@Composable
internal fun ProjectScreen(
    state: ProjectState,
    actions: ProjectActions,
    wrap: Boolean,
    modifier: Modifier = Modifier,
    hinge: Hinge? = null,
    scroll: ProjectScroll = rememberProjectScroll(state.viewer, state.folder.path),
) {
    FoldSplit(
        hinge = hinge,
        modifier = modifier,
        single = {
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .consumeWindowInsets(WindowInsets.safeDrawing),
            ) {
                val viewer = state.viewer
                if (viewer != null) {
                    ProjectHeader(state, actions, showTabs = false)
                    ViewerPane(viewer, wrap, actions, scroll.viewer)
                } else {
                    ProjectHeader(state, actions, showTabs = true)
                    ProjectLists(state, actions, scroll)
                }
            }
        },
        top = {
            val viewer = state.viewer
            if (viewer != null) {
                ViewerPane(viewer, wrap, actions, scroll.viewer, showClose = true)
            } else {
                ListNote(stringResource(R.string.files_pick_below))
            }
        },
        bottom = {
            Column(modifier = Modifier.fillMaxSize()) {
                ProjectHeader(state, actions, showTabs = true)
                ProjectLists(state, actions, scroll)
            }
        },
    )
}

/** The back button, the title, and the Changes and Files tabs when git is there to offer Changes. */
@Composable
private fun ProjectHeader(
    state: ProjectState,
    actions: ProjectActions,
    showTabs: Boolean,
) {
    val spacing = RafiqTheme.spacing
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(spacing.xSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = actions.onBack) {
                Icon(
                    painter = painterResource(R.drawable.ic_back),
                    contentDescription = stringResource(R.string.back),
                    modifier = Modifier.size(spacing.icon),
                    tint = RafiqTheme.colors.text,
                )
            }
            Text(
                text = stringResource(R.string.files_title),
                style = MaterialTheme.typography.titleLarge,
                color = RafiqTheme.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (showTabs && state.hasGit && !state.noProjectFolder) ProjectTabs(state.tab, actions.onTab)
    }
}

@Composable
private fun ProjectTabs(
    selected: ProjectTab,
    onTab: (ProjectTab) -> Unit,
) {
    val spacing = RafiqTheme.spacing
    val colors = RafiqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.medium),
        horizontalArrangement = Arrangement.spacedBy(spacing.small),
    ) {
        for (tab in ProjectTab.entries) {
            val label = if (tab == ProjectTab.CHANGES) R.string.files_tab_changes else R.string.files_tab_files
            FilterChip(
                selected = tab == selected,
                onClick = { onTab(tab) },
                label = { Text(stringResource(label), maxLines = 1) },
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
    HorizontalDivider(color = colors.border, thickness = spacing.hairline)
}

/** The list the selected tab shows, or why there is none to show. */
@Composable
private fun ProjectLists(
    state: ProjectState,
    actions: ProjectActions,
    scroll: ProjectScroll,
) {
    when {
        state.noProjectFolder -> NoProjectFolder()
        !state.hasGit || state.tab == ProjectTab.FILES -> FolderList(state.folder, state.hasGit, actions, scroll.folder)
        else -> ChangesList(state.changes, actions, scroll.changes)
    }
}

/** The whole screen's answer when the session's folder is one your server never shows. */
@Composable
private fun NoProjectFolder() {
    Column(
        modifier = Modifier.fillMaxSize().padding(RafiqTheme.spacing.medium),
        verticalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small),
    ) {
        Text(
            text = stringResource(R.string.files_problem_no_project_title),
            style = MaterialTheme.typography.titleMedium,
            color = RafiqTheme.colors.text,
        )
        BodyText(stringResource(R.string.files_problem_no_project))
    }
}
