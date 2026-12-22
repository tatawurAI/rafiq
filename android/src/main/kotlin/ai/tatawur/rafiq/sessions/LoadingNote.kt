package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview

/** A spinner above [text], centred, for a wait you cannot act on. Read out as the text alone. */
@Composable
internal fun LoadingNote(text: String) {
    Box(modifier = Modifier.fillMaxSize().padding(RafiqTheme.spacing.medium), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.semantics(mergeDescendants = true) {},
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(RafiqTheme.spacing.smallMedium),
        ) {
            CircularProgressIndicator(color = RafiqTheme.colors.accent)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = RafiqTheme.colors.textMuted)
        }
    }
}

@Preview(name = "Session loading", widthDp = 360, heightDp = 480)
@Composable
private fun LoadingNotePreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            LoadingNote("Loading session")
        }
    }
}
