package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay

/**
 * Why a list or the viewer has nothing to show, in a plain sentence. "Try again" shows when that could help,
 * and stays off for as long as your server asked the app to wait. "Pair again" shows when your server no
 * longer accepts this phone.
 */
@Composable
internal fun ProblemNote(
    failure: Loadable.Failed,
    onRetry: () -> Unit,
    onPairAgain: () -> Unit,
) {
    val problem = failure.problem
    val waitMs = failure.retryAfterMs
    // Keyed on the failure object, so each new refusal waits afresh.
    var waiting by remember(failure) { mutableStateOf(waitMs != null && waitMs > 0) }
    if (waitMs != null) {
        LaunchedEffect(failure) {
            delay(waitMs)
            waiting = false
        }
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(RafiqTheme.spacing.medium),
        verticalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small),
    ) {
        BodyText(stringResource(problem.message))
        if (waiting && waitMs != null) {
            val seconds = ((waitMs + MS_PER_SECOND - 1) / MS_PER_SECOND).toInt()
            BodyText(pluralStringResource(R.plurals.files_retry_in, seconds, seconds))
        }
        if (problem.retryable) {
            OutlinedButton(onClick = onRetry, enabled = !waiting) { Text(stringResource(R.string.files_try_again)) }
        }
        if (problem == FileProblem.UNAUTHORIZED || problem == FileProblem.IDENTITY_REFUSED) {
            OutlinedButton(onClick = onPairAgain) { Text(stringResource(R.string.files_pair_again)) }
        }
    }
}

private const val MS_PER_SECOND = 1000L

/** A short line in place of a list: loading, empty, or nothing picked yet. */
@Composable
internal fun ListNote(text: String) {
    Box(modifier = Modifier.fillMaxWidth().padding(RafiqTheme.spacing.medium), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = RafiqTheme.colors.textMuted)
    }
}

/** A note inside a list, such as "Only the first 1000 changed files are listed." */
@Composable
internal fun InlineNote(text: String) {
    Text(
        text = text,
        modifier =
            Modifier.fillMaxWidth().padding(
                horizontal = RafiqTheme.spacing.medium,
                vertical = RafiqTheme.spacing.small,
            ),
        style = MaterialTheme.typography.bodySmall,
        color = RafiqTheme.colors.textMuted,
    )
}

/** A heading inside a list. */
@Composable
internal fun SectionLabel(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(horizontal = RafiqTheme.spacing.medium, vertical = RafiqTheme.spacing.small),
        style = MaterialTheme.typography.labelSmall,
        color = RafiqTheme.colors.textMuted,
    )
}

@Composable
internal fun BodyText(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = RafiqTheme.colors.textSecondary)
}
