package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource

/** One action in the session header's menu. */
internal enum class SessionMenuItem(
    @param:StringRes val label: Int,
) {
    STOP_THREAD(R.string.cancel_turn),
    FILES(R.string.files_open),
    HOOKS(R.string.session_menu_hooks),
}

/**
 * What the session header's menu offers, in order. The header itself keeps only the back button, the title, the
 * Chat and Terminal toggle and this menu, so a narrow phone has room for the session's name.
 *
 * @param canStopThread the selected thread is working and Chat is shown.
 * @param hasFiles the session has a project to browse.
 * @param hasHooks the session runs in tmux, so its Chat hooks can be set up or removed.
 */
internal fun sessionMenuItems(
    canStopThread: Boolean,
    hasFiles: Boolean,
    hasHooks: Boolean,
): List<SessionMenuItem> =
    buildList {
        if (canStopThread) add(SessionMenuItem.STOP_THREAD)
        if (hasFiles) add(SessionMenuItem.FILES)
        if (hasHooks) add(SessionMenuItem.HOOKS)
    }

/** The header's menu. Shows nothing when [items] is empty. */
@Composable
internal fun SessionMenu(
    items: List<SessionMenuItem>,
    onSelect: (SessionMenuItem) -> Unit,
) {
    if (items.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(
                painter = painterResource(R.drawable.ic_more),
                contentDescription = stringResource(R.string.session_menu),
                modifier = Modifier.size(RafiqTheme.spacing.icon),
                tint = RafiqTheme.colors.text,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { item ->
                DropdownMenuItem(
                    text = { Text(stringResource(item.label)) },
                    onClick = {
                        open = false
                        onSelect(item)
                    },
                )
            }
        }
    }
}
