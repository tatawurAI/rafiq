package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.client.ApprovalCard
import ai.tatawur.rafiq.client.ApprovalText
import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.SessionListItem
import ai.tatawur.rafiq.client.push.notificationLabel
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.ApprovalOptionKind
import ai.tatawur.rafiq.sessions.previewLine

// The cover-screen widget's logic, free of Android so it runs in JVM tests: what the widget shows, and which
// path each of its buttons takes. The widget itself (CoverWidget) only draws a CoverView.

/** What the cover-screen widget shows. */
sealed interface CoverView {
    /** No paired server, or your server no longer accepts this phone. The widget says to open Rafiq. */
    data object NotPaired : CoverView

    /**
     * The phone is locked, or its screen just went off. The widget shows what the lock-screen notification
     * shows and nothing more: no session name, no line of text, no command.
     *
     * @property needsYou true when a session waits on you, so the widget says "An agent needs you".
     */
    data class Locked(
        val needsYou: Boolean,
    ) : CoverView

    /** Unlocked, paired, and no session to show. */
    data object Empty : CoverView

    /**
     * Unlocked: one card per session, the ones that need you first.
     *
     * @property more sessions that did not fit, which the widget counts and leaves to the app.
     */
    data class Cards(
        val cards: List<CoverCard>,
        val more: Int,
    ) : CoverView
}

/**
 * One session on the cover screen.
 *
 * @property label the session's title, or its project folder's name when it has none.
 * @property lastLine the newest message's first line, plain text, or null when there is none yet.
 * @property approval the oldest approval waiting on you, or null.
 * @property moreApprovals approvals waiting behind [approval].
 * @property canReply true when the card offers quick replies and voice: no approval waits and the agent is
 *   not in the middle of a turn. Quick replies hide while an approval waits, as in the composer, so they are
 *   never mistaken for an answer.
 * @property note what happened to the last answer sent from this card, or null.
 */
data class CoverCard(
    val sessionId: String,
    val label: String,
    val status: AgentState,
    val lastLine: String?,
    val approval: CoverApproval?,
    val moreApprovals: Int,
    val canReply: Boolean,
    val note: CoverNote?,
)

/**
 * An approval as a cover card shows it. The card never answers "allow" itself: Approve opens the Approve
 * screen with the whole request, after you unlock the phone.
 *
 * @property firstLine the request's first line. The card says how many lines there are, and the Approve
 *   screen shows all of them.
 * @property lineCount lines in the whole request.
 * @property denyOptionId the option Deny sends, or null when the agent offers no deny option.
 * @property canApprove true when the agent offers an option other than deny.
 */
data class CoverApproval(
    val approvalId: String,
    val firstLine: String,
    val lineCount: Int,
    val denyOptionId: String?,
    val canApprove: Boolean,
)

/** What happened to an answer sent from a card, shown on that card until the next refresh replaces it. */
enum class CoverNote {
    SENT,
    ALREADY_ANSWERED,
    BUSY,
    UNREACHABLE,
    FAILED,
    ;

    companion object {
        /** The note for [result], or null when there is nothing to say, as when this phone was unpaired. */
        fun of(result: CommandResult<*>): CoverNote? =
            when (result) {
                is CommandResult.Ok -> SENT
                CommandResult.Gone -> ALREADY_ANSWERED
                CommandResult.Busy -> BUSY
                is CommandResult.Failed -> FAILED
                CommandResult.Unauthorized -> null
                CommandResult.Offline, CommandResult.NotFound, is CommandResult.RateLimited -> UNREACHABLE
            }
    }
}

/** Builds the [CoverView] from the app's session list. */
object CoverModel {
    /** Cards the cover screen has room for, scrolling. The rest are counted. */
    const val MAX_CARDS = 6

    /**
     * @param locked true when the phone is locked or its screen is off. Nothing about a session is shown then.
     * @param paired false when there is no pairing or your server refused this phone.
     * @param notes the last answer's outcome per session id.
     */
    fun of(
        items: List<SessionListItem>,
        locked: Boolean,
        paired: Boolean,
        notes: Map<String, CoverNote> = emptyMap(),
        maxCards: Int = MAX_CARDS,
    ): CoverView =
        when {
            !paired -> {
                CoverView.NotPaired
            }

            locked -> {
                CoverView.Locked(needsYou = items.any { it.needsYou })
            }

            items.isEmpty() -> {
                CoverView.Empty
            }

            else -> {
                val ordered = items.sortedBy(::urgency)
                CoverView.Cards(
                    cards = ordered.take(maxCards).map { card(it, notes[it.session.id]) },
                    more = (ordered.size - maxCards).coerceAtLeast(0),
                )
            }
        }

    // Earlier ranks come first. sortedBy is stable, so the list's newest-first order holds within a rank.
    private enum class Urgency { NEEDS_YOU, ERROR, WORKING, OTHER }

    private fun urgency(item: SessionListItem): Urgency =
        when {
            item.needsYou -> Urgency.NEEDS_YOU
            item.session.status == AgentState.ERROR -> Urgency.ERROR
            item.session.status == AgentState.WORKING -> Urgency.WORKING
            else -> Urgency.OTHER
        }

    private fun card(
        item: SessionListItem,
        note: CoverNote?,
    ): CoverCard {
        val approval = item.openApprovals.firstOrNull()?.let(::approval)
        return CoverCard(
            sessionId = item.session.id,
            label = item.session.notificationLabel(),
            status = item.session.status,
            lastLine = item.lastLine?.let(::previewLine)?.takeIf { it.isNotBlank() },
            approval = approval,
            moreApprovals = (item.openApprovals.size - 1).coerceAtLeast(0),
            canReply = approval == null && item.session.status != AgentState.WORKING,
            note = note,
        )
    }

    private fun approval(card: ApprovalCard): CoverApproval {
        val text = ApprovalText.of(card, expanded = false)
        return CoverApproval(
            approvalId = card.id,
            firstLine = text.lines.firstOrNull()?.takeIf { it.isNotBlank() } ?: card.description,
            lineCount = text.lineCount,
            denyOptionId = card.options.firstOrNull { it.kind == ApprovalOptionKind.DENY }?.id,
            canApprove = card.options.any { it.kind != ApprovalOptionKind.DENY },
        )
    }

    /**
     * The sessions the widget draws from: the app's cache and the widget's own latest fetch, one per session,
     * keeping whichever was updated later. A tie goes to [fetched], the newer read. Newest update first.
     */
    fun merge(
        cached: List<SessionListItem>,
        fetched: List<SessionListItem>,
    ): List<SessionListItem> {
        val byId = LinkedHashMap<String, SessionListItem>()
        cached.forEach { byId[it.session.id] = it }
        fetched.forEach { item ->
            val held = byId[item.session.id]
            if (held == null || item.session.updatedAtMs >= held.session.updatedAtMs) byId[item.session.id] = item
        }
        return byId.values.sortedByDescending { it.session.updatedAtMs }
    }
}

/** A button or tap on the cover widget. */
sealed interface CoverAction {
    /** The locked widget: unlock, then show the cards. */
    data object Unlock : CoverAction

    /** Open the session in the app. */
    data class Open(
        val sessionId: String,
    ) : CoverAction

    /** Open the Approve screen for [approvalId]. */
    data class Approve(
        val sessionId: String,
        val approvalId: String,
    ) : CoverAction

    /** Answer [approvalId] with its deny option. */
    data class Deny(
        val sessionId: String,
        val approvalId: String,
        val optionId: String,
    ) : CoverAction

    /** Send [text] to the session as a prompt. */
    data class QuickReply(
        val sessionId: String,
        val text: String,
    ) : CoverAction

    /** Dictate a reply to the session on the phone. */
    data class Voice(
        val sessionId: String,
    ) : CoverAction

    /** The session this action is about, or null for [Unlock]. */
    val session: String?
        get() =
            when (this) {
                Unlock -> null
                is Open -> sessionId
                is Approve -> sessionId
                is Deny -> sessionId
                is QuickReply -> sessionId
                is Voice -> sessionId
            }

    /**
     * True when the phone must be unlocked before this action does anything, as for the notification's Approve
     * and Reply. Only Deny skips it, as Deny from the notification does: refusing cannot make an agent act.
     */
    val needsUnlock: Boolean
        get() = this !is Deny

    /**
     * True when this action ends on the Approve screen, which asks for the approval lock's biometric Keystore
     * key before it sends anything. Approve is the only action that can let an agent run a command it asked
     * about, and no cover-screen path sends an allow option directly.
     */
    val opensApproveScreen: Boolean
        get() = this is Approve
}

/**
 * The last session the cover screen showed, for the app to open when you unfold the phone.
 *
 * @property atMs when the cover screen showed it, in milliseconds since the Unix epoch.
 * @property tapped true when you acted on its card. False when it was only the top card.
 */
data class CoverShown(
    val sessionId: String,
    val atMs: Long,
    val tapped: Boolean,
) {
    companion object {
        /**
         * What to remember after the cover screen drew [view] at [nowMs]. A card you acted on stays the answer
         * while the cover screen still shows it. Otherwise the top card is, since that is the one you saw first.
         * A locked or empty cover screen showed no session, so [previous] stands.
         */
        fun afterRender(
            previous: CoverShown?,
            view: CoverView,
            nowMs: Long,
        ): CoverShown? {
            val cards = (view as? CoverView.Cards)?.cards.orEmpty()
            val tappedStillShown = previous?.tapped == true && cards.any { it.sessionId == previous.sessionId }
            val top = cards.firstOrNull()
            return when {
                tappedStillShown -> previous?.copy(atMs = nowMs)
                top != null -> CoverShown(top.sessionId, nowMs, tapped = false)
                else -> previous
            }
        }

        /** What to remember after you acted on a card at [nowMs]. */
        fun afterTap(
            action: CoverAction,
            nowMs: Long,
        ): CoverShown? = action.session?.let { CoverShown(it, nowMs, tapped = true) }
    }
}
