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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** Why a list or the viewer has nothing to show, in a plain sentence, with "Try again" when that could help. */
@Composable
internal fun ProblemNote(
    problem: FileProblem,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(RafiqTheme.spacing.medium),
        verticalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.small),
    ) {
        BodyText(stringResource(problem.message))
        if (problem.retryable) {
            OutlinedButton(onClick = onRetry) { Text(stringResource(R.string.files_try_again)) }
        }
    }
}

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
