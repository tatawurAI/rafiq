package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.api.DiffScope
import androidx.annotation.StringRes

@StringRes
internal fun changeLabel(change: FileChangeKind): Int =
    when (change) {
        FileChangeKind.ADDED -> R.string.change_added
        FileChangeKind.MODIFIED -> R.string.change_modified
        FileChangeKind.DELETED -> R.string.change_deleted
        FileChangeKind.RENAMED -> R.string.change_renamed
        FileChangeKind.UNKNOWN -> R.string.change_unknown
    }

@StringRes
internal fun scopeLabel(scope: DiffScope): Int =
    when (scope) {
        DiffScope.STAGED -> R.string.changes_scope_staged
        DiffScope.UNSTAGED -> R.string.changes_scope_unstaged
        DiffScope.HEAD, DiffScope.UNKNOWN -> R.string.changes_scope_head
    }

@StringRes
internal fun nothingChanged(scope: DiffScope): Int =
    when (scope) {
        DiffScope.STAGED -> R.string.changes_none_staged
        DiffScope.UNSTAGED -> R.string.changes_none_unstaged
        DiffScope.HEAD, DiffScope.UNKNOWN -> R.string.changes_none_head
    }
