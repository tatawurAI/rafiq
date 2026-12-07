package ai.tatawur.rafiq.widget

import ai.tatawur.rafiq.protocol.AgentState
import androidx.compose.runtime.Composable
import androidx.glance.preview.ExperimentalGlancePreviewApi
import androidx.glance.preview.Preview

// The cover widget's states at the Flex Window's size.

private val previewCards =
    CoverView.Cards(
        cards =
            listOf(
                CoverCard(
                    sessionId = "s1",
                    label = "weather-app",
                    status = AgentState.WAITING_ON_YOU,
                    lastLine = "I will run the migration next.",
                    approval =
                        CoverApproval(
                            "a1",
                            "./gradlew :app:migrate",
                            1,
                            canDeny = true,
                            canApprove = true,
                        ),
                    moreApprovals = 1,
                    canReply = false,
                    note = null,
                    itemId = 0,
                ),
                CoverCard(
                    sessionId = "s2",
                    label = "docs-site",
                    status = AgentState.DONE,
                    lastLine = "The build passes and the links are fixed.",
                    approval = null,
                    moreApprovals = 0,
                    canReply = true,
                    note = CoverNote.SENT,
                    itemId = 1,
                ),
            ),
        more = 2,
    )

@OptIn(ExperimentalGlancePreviewApi::class)
@Preview(widthDp = 352, heightDp = 339)
@Composable
private fun CoverCardsPreview() {
    CoverContent(previewCards)
}

@OptIn(ExperimentalGlancePreviewApi::class)
@Preview(widthDp = 352, heightDp = 339)
@Composable
private fun CoverLockedPreview() {
    CoverContent(CoverView.Locked(needsYou = true))
}

@OptIn(ExperimentalGlancePreviewApi::class)
@Preview(widthDp = 352, heightDp = 339)
@Composable
private fun CoverEmptyPreview() {
    CoverContent(CoverView.Empty)
}
