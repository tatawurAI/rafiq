package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.CatchUpProgress
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

/**
 * What the chat shows while it catches up with your server: "Loading session", then, once catching up is slow,
 * how many updates have arrived. Never part of the chat itself, so nothing jumps when the chat is drawn.
 */
@Composable
internal fun SessionLoadingNote(catchUp: CatchUpProgress?) {
    val text =
        if (catchUp == null) {
            stringResource(R.string.session_loading)
        } else {
            val total = catchUp.total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            pluralStringResource(R.plurals.session_catching_up, total, catchUp.applied, catchUp.total)
        }
    CenteredNote(text)
}

@Preview(name = "Session loading", widthDp = 360)
@Composable
private fun SessionLoadingNotePreview() {
    RafiqTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column {
                Column(Modifier.height(120.dp)) { SessionLoadingNote(catchUp = null) }
                Column(Modifier.height(120.dp)) { SessionLoadingNote(CatchUpProgress(applied = 1_240, total = 3_000)) }
            }
        }
    }
}
