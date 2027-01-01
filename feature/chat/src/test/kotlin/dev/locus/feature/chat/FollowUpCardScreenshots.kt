package dev.locus.feature.chat

import androidx.compose.runtime.CompositionLocalProvider
import dev.locus.core.model.FollowUp
import dev.locus.core.model.FollowUpState
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** The chat card under a turn that set a follow-up (docs/design/scheduled-runs.md, "Follow-ups"), in each state. */
class FollowUpCardScreenshots : ScreenshotTest() {
    private val nine = java.time.LocalDateTime.of(2026, 11, 10, 9, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun plan(state: FollowUpState) = FollowUp(state.name, "c", nine, "", "", 0, state)

    private fun card(id: String?, reason: String) = ChatItem.FollowUpSet("a:$id", id, reason)

    @Test
    fun cards() = snap("follow-up-chat-card", heightDp = 2100, variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) {
        CompositionLocalProvider(LocalFollowUps provides FollowUpActions(FollowUpState.entries.map(::plan).associateBy { it.id }, cancel = {})) {
            OnScreen {
                FollowUpCard(card("WAITING", "See if the parcel from Lisbon has arrived"))
                FollowUpCard(card("RUNNING", "Check the build on the release branch"))
                FollowUpCard(card("DONE", "See whether the council answered"))
                FollowUpCard(card("NO_NEWS", "Look for concert tickets"))
                FollowUpCard(card("FAILED", "Check the flight price"))
                FollowUpCard(card("CANCELLED", "See if the repair is done"))
                FollowUpCard(card("MISSED", "Read the morning's results"))
                FollowUpCard(card("SKIPPED", "See if the other flat is free"))
                FollowUpCard(card(null, "See if the paper is out"))
            }
        }
    }
}
