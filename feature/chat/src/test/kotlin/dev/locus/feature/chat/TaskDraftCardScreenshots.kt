package dev.locus.feature.chat

import androidx.compose.runtime.CompositionLocalProvider
import dev.locus.core.model.ScheduleIntervals
import dev.locus.core.model.TaskProposal
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Variant
import org.junit.Test

/** The chat card under a turn that proposed a scheduled task (docs/design/scheduled-runs.md, "From a chat"). */
class TaskDraftCardScreenshots : ScreenshotTest() {
    private val weather = ChatItem.TaskDraft(
        "a1:t1:task", "a1:t1",
        TaskProposal(
            "Morning weather",
            "Check the weather in Lisbon this morning and tell me if I need an umbrella, a jacket or sunscreen today. Mention any warnings.",
            ScheduleIntervals.DAILY.minutes, 7 * 60 + 30,
        ),
    )
    private val review = ChatItem.TaskDraft(
        "a2:t1:task", "a2:t1",
        TaskProposal("Weekly spending review", "Total last week's receipts by category and say what changed.", ScheduleIntervals.WEEKLY.minutes, 18 * 60),
    )
    private val inbox = ChatItem.TaskDraft("a3:t1:task", "a3:t1", TaskProposal("Inbox check", "Anything new in my inbox that needs an answer today?", ScheduleIntervals.HOURLY.minutes, null))

    /** Waiting, dismissed and saved, in light, dark and at 200% font. */
    @Test
    fun cards() = snap("task-draft-chat-card", heightDp = 1400, variants = listOf(Variant.Light360, Variant.Dark411, Variant.Font200)) {
        CompositionLocalProvider(LocalTaskDrafts provides TaskDraftActions(review = {}, openTasks = {})) {
            OnScreen {
                TaskDraftCard(weather, state = TaskDraftState.Waiting)
                TaskDraftCard(inbox, state = TaskDraftState.Dismissed)
                TaskDraftCard(review, state = TaskDraftState.Saved)
            }
        }
    }
}
