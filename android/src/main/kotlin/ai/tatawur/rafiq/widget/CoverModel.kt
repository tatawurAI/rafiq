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
 * @property itemId the card's id in the widget's list, the same for a session for as long as the process lives.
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
    val itemId: Long,
)

/**
 * An approval as a cover card shows it. The card never answers "allow" itself: Approve opens the Approve
 * screen with the whole request, after you unlock the phone.
 *
 * @property firstLine the request's first line. The card says how many lines there are, and the Approve
 *   screen shows all of them.
 * @property lineCount lines in the whole request.
 * @property canDeny true when the agent offers a deny option. Deny looks that option up again when you tap it
 *   (see [CoverModel.denyOption]); the widget's buttons never carry an option id.
 * @property canApprove true when the agent offers an option other than deny.
 */
data class CoverApproval(
    val approvalId: String,
    val firstLine: String,
    val lineCount: Int,
    val canDeny: Boolean,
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
     * @param ids gives each session's card its list id.
     */
    @Suppress("LongParameterList") // Each input is one fact the view depends on; the last two have defaults.
    fun of(
        items: List<SessionListItem>,
        locked: Boolean,
        paired: Boolean,
        notes: Map<String, CoverNote> = emptyMap(),
        ids: StableIds = StableIds(),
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
                    cards = ordered.take(maxCards).map { card(it, notes[it.session.id], ids.of(it.session.id)) },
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
        itemId: Long,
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
            itemId = itemId,
        )
    }

    private fun approval(card: ApprovalCard): CoverApproval {
        val text = ApprovalText.of(card, expanded = false)
        return CoverApproval(
            approvalId = card.id,
            firstLine = text.lines.firstOrNull()?.takeIf { it.isNotBlank() } ?: card.description,
            lineCount = text.lineCount,
            canDeny = card.options.any { it.kind == ApprovalOptionKind.DENY },
            canApprove = card.options.any { it.kind != ApprovalOptionKind.DENY },
        )
    }

    /**
     * The sessions the widget draws from. When the widget's own fetch from your server succeeded, [fetched] says
     * which sessions exist, so one your server dropped goes from the cover screen too. Each of them keeps the
     * copy, cached or fetched, that was updated later; a tie goes to the fetch. When the fetch failed, or none
     * ran yet, [fetched] is null and the cache stands. Newest update first.
     */
    fun merge(
        cached: List<SessionListItem>,
        fetched: List<SessionListItem>?,
    ): List<SessionListItem> {
        if (fetched == null) return cached.sortedByDescending { it.session.updatedAtMs }
        val cachedById = cached.associateBy { it.session.id }
        return fetched
            .map { item ->
                val held = cachedById[item.session.id]
                if (held != null && held.session.updatedAtMs > item.session.updatedAtMs) held else item
            }.sortedByDescending { it.session.updatedAtMs }
    }

    /**
     * The option Deny sends for [approvalId] in [sessionId]: that approval's own deny option, looked up in the
     * sessions the widget shows. Null when the approval is not open there, belongs to another session, or has no
     * deny option; Deny then sends nothing. A tap can only say which approval it means, so a widget host that
     * rewrites a button's extras still cannot make Deny send an allow option.
     */
    fun denyOption(
        items: List<SessionListItem>,
        sessionId: String,
        approvalId: String,
    ): String? =
        items
            .firstOrNull { it.session.id == sessionId }
            ?.openApprovals
            ?.firstOrNull { it.id == approvalId && it.sessionId == sessionId }
            ?.options
            ?.firstOrNull { it.kind == ApprovalOptionKind.DENY }
            ?.id
}

/**
 * Gives each key its own list id, the same each time it is asked for, for as long as this object lives. A hash
 * code could give two sessions the same id, and Glance would then mix up their cards.
 */
class StableIds {
    private val ids = HashMap<String, Long>()

    /** The id of [key]. */
    @Synchronized
    fun of(key: String): Long = ids.getOrPut(key) { ids.size.toLong() }
}

/** A button or tap on the cover widget. */
sealed interface CoverAction {
    /** The locked or empty widget: unlock, then show the cards. */
    data object Unlock : CoverAction

    /** The unpaired widget: open the app, which shows pairing. */
    data object OpenApp : CoverAction

    /** Open the session in the app. */
    data class Open(
        val sessionId: String,
    ) : CoverAction

    /** Open the Approve screen for [approvalId]. */
    data class Approve(
        val sessionId: String,
        val approvalId: String,
    ) : CoverAction

    /** Answer [approvalId] with its own deny option, found by [CoverModel.denyOption]. */
    data class Deny(
        val sessionId: String,
        val approvalId: String,
    ) : CoverAction

    /**
     * Send one of the widget's fixed quick replies to the session as a prompt. The button names the reply, not
     * its text, so a widget host that rewrites a button's extras cannot make it send words you did not see.
     */
    data class QuickReply(
        val sessionId: String,
        val reply: CoverReply,
    ) : CoverAction

    /** Dictate a reply to the session on the phone. */
    data class Voice(
        val sessionId: String,
    ) : CoverAction

    /** The session this action is about, or null for [Unlock] and [OpenApp]. */
    val session: String?
        get() =
            when (this) {
                Unlock, OpenApp -> null
                is Open -> sessionId
                is Approve -> sessionId
                is Deny -> sessionId
                is QuickReply -> sessionId
                is Voice -> sessionId
            }

    /** The approval this action is about, or null when it is about none. */
    val approval: String?
        get() =
            when (this) {
                is Approve -> approvalId
                is Deny -> approvalId
                else -> null
            }

    /** Where this action goes. The widget's buttons and [CoverGateActivity] do exactly what this says. */
    val route: CoverRoute
        get() =
            when (this) {
                Unlock -> CoverRoute.REDRAW
                OpenApp -> CoverRoute.OPEN_APP
                is Open -> CoverRoute.OPEN_SESSION
                is Approve -> CoverRoute.APPROVE_SCREEN
                is Deny -> CoverRoute.DENY_IN_PLACE
                is QuickReply -> CoverRoute.SEND_PROMPT
                is Voice -> CoverRoute.VOICE_SCREEN
            }
}

/** The quick replies a cover card offers. The app turns each into its text from the string resources. */
enum class CoverReply {
    YES,
    RUN_TESTS,
}

/** The paths a cover-widget action can take. Only [DENY_IN_PLACE] runs without an unlock. */
enum class CoverRoute {
    /** Deny, sent from the widget with no unlock, as Deny from a notification is: refusing cannot make an agent act. */
    DENY_IN_PLACE,

    /**
     * The Approve screen, after an unlock. It shows the whole request and asks for the approval lock's biometric
     * Keystore key before it sends anything. No cover-screen path sends an allow option itself.
     */
    APPROVE_SCREEN,

    /** Send a quick reply, after an unlock, as the notification's Reply does. */
    SEND_PROMPT,

    /** The voice reply screen, after an unlock. */
    VOICE_SCREEN,

    /** The session in the app, after an unlock. */
    OPEN_SESSION,

    /** The app, after an unlock. */
    OPEN_APP,

    /** Unlock, then draw the widget again, now with the cards. */
    REDRAW,
    ;

    /** True when the phone must be unlocked before this route does anything. */
    val needsUnlock: Boolean
        get() = this != DENY_IN_PLACE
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
         * How long a card you acted on stays the answer, from the tap: as long as an unfold still continues from
         * it. After that the top card is again, so an old tap cannot outlive that unfold.
         */
        const val TAP_HOLDS_FOR_MS = CoverMemoryWrite.FRESH_FOR_MS

        /**
         * What to remember after the cover screen drew [view] at [nowMs]. A card you acted on stays the answer,
         * with the time of the tap, while the cover screen still shows it and for at most [TAP_HOLDS_FOR_MS].
         * Otherwise the top card is, since that is the one you saw first. A locked or empty cover screen showed
         * no session, so [previous] stands.
         */
        fun afterRender(
            previous: CoverShown?,
            view: CoverView,
            nowMs: Long,
        ): CoverShown? {
            val cards = (view as? CoverView.Cards)?.cards.orEmpty()
            val tapHolds =
                previous != null &&
                    previous.tapped &&
                    nowMs - previous.atMs in 0..TAP_HOLDS_FOR_MS &&
                    cards.any { it.sessionId == previous.sessionId }
            val top = cards.firstOrNull()
            return when {
                tapHolds -> previous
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

/**
 * When the widget next checks the lock while it shows cards. A check redraws the widget for the current lock
 * state, so cards left on a phone that locked while the app was stopped go away. Checks wake the phone, and
 * Android caps how often an app may do that while idle, so a quiet cover screen is checked less often.
 */
sealed interface Recheck {
    /** Check again in [delayMs]. */
    data class Arm(
        val delayMs: Long,
    ) : Recheck

    /** Leave the check already set as it is. */
    data object Keep : Recheck

    /** No cards show, so no check is needed. */
    data object Cancel : Recheck

    companion object {
        /** After a render that changed what the widget draws. */
        const val SOON_MS = 20_000L

        /** After a check that found the same cards still showing. */
        const val CALM_MS = 60_000L

        /**
         * What to do with the check after a render that drew [next] where [previous] was drawn before.
         *
         * @param fromRecheck true when the check itself caused this render.
         */
        fun after(
            previous: CoverView,
            next: CoverView,
            fromRecheck: Boolean,
        ): Recheck =
            when {
                next !is CoverView.Cards -> Cancel

                next != previous -> Arm(SOON_MS)

                fromRecheck -> Arm(CALM_MS)

                // An unchanged render from anything else, such as the widget host asking, keeps the check set.
                else -> Keep
            }
    }
}
