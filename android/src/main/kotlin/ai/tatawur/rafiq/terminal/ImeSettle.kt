package ai.tatawur.rafiq.terminal

import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** How long the keyboard must stay hidden before the terminal takes it as closed. */
internal val IME_SETTLE: Duration = 300.milliseconds

/**
 * One item each time the keyboard, reported by this flow of visibility, has stayed hidden for [settle]: you closed
 * it, with Back or its own button. A hide that a show follows within [settle], as when the keyboard hands over from
 * one field to another, is not one.
 */
@OptIn(FlowPreview::class) // debounce
internal fun Flow<Boolean>.settledHides(settle: Duration): Flow<Unit> = debounce(settle).filter { !it }.map { }
