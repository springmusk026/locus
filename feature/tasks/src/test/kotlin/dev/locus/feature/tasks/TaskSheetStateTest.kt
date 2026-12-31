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
                notify = dev.locus.core.model.TaskNotify.PROBLEMS, tokenUnconfirmed = true,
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
    fun `an edited task can be saved once something changed, or as it is while its token waits`() {
        val task = TaskDraft("Backups", "Say what failed.", hasToken = true)
        assertFalse(task.savesOver(task))
        assertTrue(task.copy(title = "Backup alerts").savesOver(task))
        val waiting = task.copy(tokenUnconfirmed = true)
        assertTrue(waiting.savesOver(waiting))
    }

    @Test
    fun `a typed access token never goes into saved state, and whether one is saved does`() {
        val draft = TaskDraft(mode = StartMode.EVENT, trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/homelab"), token = "tk_secret", hasToken = true, tokenTopic = "https://ntfy.sh/homelab")
        val saved = TaskDraftState.toList(draft)
        assertFalse(saved.any { it == "tk_secret" }, saved.toString())
        val restored = TaskDraftState.fromList(saved)
        assertEquals("", restored.token)
        assertTrue(restored.hasToken)
        // An empty token keeps the saved one, so a restored sheet never removes it by accident.
        assertEquals(null, restored.tokenToSave)
    }

    @Test
    fun `a saved token stays with the topic's server`() {
        val draft = TaskDraft(mode = StartMode.EVENT, trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/homelab"), hasToken = true, tokenTopic = "https://ntfy.sh/homelab")
        fun topic(url: String) = draft.copy(trigger = draft.trigger.copy(topicUrl = url))
        assertTrue(topic("https://ntfy.sh/backups").keepsToken)
        // Another server: the sheet offers an empty token field, and saving it blank keeps none.
        val moved = topic("https://ntfy.example/homelab")
        assertFalse(moved.keepsToken)
        assertEquals("", moved.tokenToSave)
        assertEquals("tk_new", moved.copy(token = "tk_new").tokenToSave)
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

    @Test
    fun `starting at keeps every day at 07 30 at 07 30 across both clock changes`() {
        val zone = ZoneId.of("America/New_York")
        fun local(runs: List<ZonedDateTime>) = runs.map { it.toLocalDateTime().toString() }
        // The clocks go forward on Sunday 8 March: not 08:30 that day.
        assertEquals(
            listOf("2026-03-07T07:30", "2026-03-08T07:30", "2026-03-09T07:30"),
            local(nextRuns(7 * 60 + 30, 24 * 60, ZonedDateTime.of(2026, 3, 6, 9, 15, 0, 0, zone))),
        )
        // They go back on Sunday 1 November: not 06:30 that day.
        assertEquals(
            listOf("2026-10-31T07:30", "2026-11-01T07:30", "2026-11-02T07:30"),
            local(nextRuns(7 * 60 + 30, 24 * 60, ZonedDateTime.of(2026, 10, 30, 9, 15, 0, 0, zone))),
        )
        // Weekly from Friday: the next two Fridays at 07:30, the change in between.
        assertEquals(
            listOf("2026-03-06T07:30", "2026-03-13T07:30", "2026-03-20T07:30"),
            local(nextRuns(7 * 60 + 30, 7 * 24 * 60, ZonedDateTime.of(2026, 3, 6, 6, 0, 0, 0, zone))),
        )
    }

    @Test
    fun `an hourly task's first run is what saving waits for, also on the days the clocks change`() {
        val zone = ZoneId.of("America/New_York")
        // After the jump on 8 March, 02:30 has passed: tomorrow's 02:30, not 03:30.
        val spring = ZonedDateTime.of(2026, 3, 8, 3, 40, 0, 0, zone)
        val runs = nextRuns(2 * 60 + 30, 60, spring)
        assertEquals(listOf("2026-03-09T02:30", "2026-03-09T03:30", "2026-03-09T04:30"), runs.map { it.toLocalDateTime().toString() })
        assertEquals(runs.first(), spring.plus(java.time.Duration.ofMillis(delayUntil(2 * 60 + 30, 60, spring))))
        // In the second 01:10 on 1 November, the second 01:30 is 20 minutes away.
        val autumn = java.time.Instant.parse("2026-11-01T06:10:00Z").atZone(zone)
        assertEquals(20 * 60_000L, delayUntil(60 + 30, 60, autumn))
        assertEquals(autumn.plusMinutes(20), nextRuns(60 + 30, 60, autumn).first())
    }
}
