package dev.locus.feature.tasks

import dev.locus.core.model.QuietHours
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The task editor's draft as the saved state holds it, and the run times "Starting at" lists. */
class TaskSheetStateTest {

    @Test
    fun `a draft comes back from the saved state field for field`() {
        val drafts = listOf(
            TaskDraft(),
            TaskDraft.morningDigest(TaskConditions(requiresCharging = true, unmeteredOnly = true, batteryNotLow = false), "Morning digest"),
            TaskDraft(
                title = "Backup alerts", prompt = "Say what failed.\nAnd why.", intervalMinutes = 90, mode = StartMode.EVENT,
                trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/homelab", contains = "backup", minPriority = 4),
                apps = "com.example.a, com.example.b", quietOn = true, quietFrom = "23:00", quietTo = "06:30",
                token = "tk_secret", hasToken = true, clearToken = false, firstRunAt = 7 * 60 + 30, keepRuns = 200,
                notify = dev.locus.core.model.TaskNotify.PROBLEMS,
            ),
        )
        drafts.forEach { draft ->
            val saved = TaskDraftState.toList(draft)
            assertEquals(TaskDraftState.SIZE, saved.size)
            // Everything but a typed access token, which stays in memory only (#595).
            assertEquals(draft.copy(token = ""), TaskDraftState.fromList(saved))
        }
        // The open sheet too, with what it holds.
        val edit = SheetTarget.Edit("t1", "Backup alerts", drafts[2].copy(token = ""))
        val restored = with(SheetTargetSaver) { androidx.compose.runtime.saveable.SaverScope { true }.save(edit) }!!
        assertEquals(edit, SheetTargetSaver.restore(restored))
        val blank = with(SheetTargetSaver) { androidx.compose.runtime.saveable.SaverScope { true }.save(SheetTarget.New()) }!!
        assertEquals(SheetTarget.New(), SheetTargetSaver.restore(blank))
    }

    @Test
    fun `a typed access token never goes into saved state, and whether one is saved does`() {
        val draft = TaskDraft(mode = StartMode.EVENT, trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/homelab"), token = "tk_secret", hasToken = true)
        val saved = TaskDraftState.toList(draft)
        assertFalse(saved.any { it == "tk_secret" }, saved.toString())
        val restored = TaskDraftState.fromList(saved)
        assertEquals("", restored.token)
        assertTrue(restored.hasToken)
        // An empty token keeps the saved one, so a restored sheet never removes it by accident.
        assertEquals(null, restored.tokenToSave)
    }

    @Test
    fun `editing a task fills in its time of day, which only a period of whole days offers`() {
        val task = dev.locus.core.model.ScheduledTask("t", "Morning digest", "Digest", 1_440, enabled = true, lastRunAt = null, lastSummary = null)
        assertEquals(7 * 60, TaskDraft.of(task, timeOfDay = 7 * 60).firstRunAt)
        // A task on a plain period has none yet: the sheet offers to set one.
        assertEquals(null, TaskDraft.of(task).firstRunAt)
        // Picking another time is a change to save.
        val initial = TaskDraft.of(task, timeOfDay = 7 * 60)
        kotlin.test.assertNotEquals(initial, initial.copy(firstRunAt = 6 * 60 + 30))
        kotlin.test.assertTrue(runsOnDays(1_440) && runsOnDays(10_080) && runsOnDays(2_880))
        kotlin.test.assertFalse(runsOnDays(360) || runsOnDays(60) || runsOnDays(90) || runsOnDays(0))
    }

    @Test
    fun `starting at lists the next runs from the chosen time, or from now`() {
        val zone = ZoneId.of("Asia/Kathmandu")
        val now = ZonedDateTime.of(2026, 11, 26, 9, 15, 0, 0, zone)
        // 07:30 has passed today, so every day at 07:30 starts tomorrow.
        assertEquals(
            listOf(27, 28, 29).map { ZonedDateTime.of(2026, 11, it, 7, 30, 0, 0, zone) },
            nextRuns(7 * 60 + 30, 24 * 60, now),
        )
        // Hourly from 18:00 today.
        assertEquals(
            listOf(18, 19, 20).map { ZonedDateTime.of(2026, 11, 26, it, 0, 0, 0, zone) },
            nextRuns(18 * 60, 60, now),
        )
        // No start time: right after saving, then once a period.
        assertEquals(listOf(now, now.plusHours(6), now.plusHours(12)), nextRuns(null, 6 * 60, now))
        assertEquals(QuietHours.clock(10 * 60), "10:00")
        assertEquals(10 * 60, nextWholeHour(now.toInstant().toEpochMilli(), zone))
    }
}
