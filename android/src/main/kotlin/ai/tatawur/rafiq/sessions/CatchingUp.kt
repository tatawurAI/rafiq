package ai.tatawur.rafiq.sessions

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics

// A chat shown from your phone's cache before your server confirmed it is current (ADR 0025).

/**
 * [this] for a chat that may be behind your server (ADR 0025): no sign-in or preview opens from it. Approvals and
 * port actions are refused by the state holder, and their buttons are off through [LocalCatchingUp].
 */
internal fun SessionActions.whileCatchingUp(): SessionActions = copy(onOpenSignIn = null, onOpenPreview = null)

/**
 * True while the chat shows from your phone's cache because your server has not confirmed it yet (ADR 0025). The
 * buttons that would act on something stale, an approval's answers, a question set's Send and Skip, Open on a port
 * and Go in the Previews sheet, read it and are off. Not static: only those buttons read it, so a change redraws
 * them and not the whole chat.
 */
internal val LocalCatchingUp = compositionLocalOf { false }

/** Says the chat shows from your phone's cache while your server confirms it, and why actions wait. */
@Composable
internal fun CatchingUpNote() {
    Text(
        text = stringResource(R.string.session_catching_up),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall,
        color = RafiqTheme.colors.textMuted,
    )
}
