package dev.locus.feature.tasks

import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.data.tasks.ScheduleState
import dev.locus.core.data.tasks.ScheduledRun
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerHealth
import dev.locus.core.model.TriggerSource
import dev.locus.core.data.tasks.triggers.TriggerState
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import dev.locus.core.testing.FakeCalendarReader
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** The task list in the joined look (docs/design/scheduled-runs.md, "The list"), in each of its states. */
class TaskListScreenshots : ScreenshotTest() {
    @get:Rule
    val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())
    private val now = System.currentTimeMillis()
    private val g by lazy { TestGraph(scope) }

    @After
    fun tearDown() = scope.cancel()

    private class Run(val minutesAgo: Long, val text: String, val outcome: TaskRunOutcome = TaskRunOutcome.DONE)

    private suspend fun task(title: String, minutes: Long, next: Long?, last: Run? = null, timeOfDay: Int? = null): String {
        val id = g.tasks.create(title, "Look at it and say what's new, in a few lines.", minutes, firstRunMinuteOfDay = timeOfDay)
        if (last != null) ran(id, last)
        g.taskWork.setSchedule(id, next?.let { ScheduleState(nextAt = it) })
        return id
    }

    private suspend fun ran(id: String, last: Run) {
        g.tasks.recordRun(id, "run-$id", last.text, last.outcome)
        g.database.scheduledTaskDao.upsert(g.database.scheduledTaskDao.get(id)!!.copy(lastRunAt = now - last.minutesAgo * MINUTE))
    }

    private fun at(days: Long, hour: Int): Long = LocalDate.now().plusDays(days).atTime(LocalTime.of(hour, 0)).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private suspend fun comingUp() {
        task("Morning news", 1_440, at(1, 7), Run(120, "Three stories, and rain in Lisbon all weekend."), timeOfDay = 7 * 60)
        task("Weekly review of the garden-app backlog", 10_080, at(4, 9), Run(4_300, "Five issues are older than a month."), timeOfDay = 9 * 60)
    }

    private suspend fun failed() = task("Backup watch", 360, now + 5 * 60 * MINUTE, Run(20, "Failed: The disk on nas.local is full.", TaskRunOutcome.FAILED))

    private fun show(name: String, heightDp: Int = 1040, variants: List<Variant> = Variant.look, steps: List<Step> = emptyList(), build: suspend () -> Int) {
        val size = runBlocking { build() }
        val vm = main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io)).also { it.clock = { now } }
        runBlocking { withTimeout(10_000) { vm.uiState.first { it is TasksUiState.Ready && it.tasks.size == size } } }
        snap(name, heightDp, variants, steps) { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) }
    }

    /** As the chosen drawing: one failed, two coming up, the ideas and New task. */
    @Test
    fun oneFailed() = show("tasks-list-failed") { comingUp(); failed(); 3 }

    @Test
    fun failedOpened() = show("tasks-list-failed-opened", heightDp = 1300, steps = listOf(Step.Tap("Backup watch"))) { comingUp(); failed(); 3 }

    @Test
    fun allFine() = show("tasks-list-fine") { comingUp(); 2 }

    /** Three failures are one surface, the latest with its buttons. */
    @Test
    fun severalFailed() = show("tasks-list-several-failed", heightDp = 1300, build = ::threeFailures)

    /** Opened, the one whose key is missing offers its run first and links to the page. */
    @Test
    fun severalFailedOpened() = show("tasks-list-several-failed-opened", heightDp = 1500, steps = listOf(Step.Tap("Issue triage")), build = ::threeFailures)

    private suspend fun threeFailures(): Int {
        comingUp()
        failed()
        task("Issue triage", 720, now + 9 * 60 * MINUTE, Run(200, "Failed: OpenAI has no API key. Add it in Settings → Models and network.", TaskRunOutcome.FAILED))
        val mail = g.tasks.create("Invoices", "Summarise the invoice.", 60, trigger = TaskTrigger(TriggerSource.MAIL))
        g.tasks.setTriggerState(mail, TriggerState(health = TriggerHealth.ERROR, message = "The mail server ended the connection.", checkedAt = now - 5 * MINUTE))
        return 5
    }

    /** Waiting for the calendar's permission, on amber above the red. */
    @Test
    fun needsAccess() = show("tasks-list-needs-access", heightDp = 1300) {
        val standup = g.tasks.create("Standup prep", "Before standup, list what I did yesterday.", 60, trigger = TaskTrigger(TriggerSource.CALENDAR))
        g.tasks.setTriggerState(standup, TriggerState(health = TriggerHealth.NO_PERMISSION, message = "Locus can't read the calendar."))
        comingUp()
        failed()
        4
    }

    /** Opened on amber and on red: the last result is still there, and a failed run's source says that it's offline. */
    @Test
    fun problemsOpened() = show("tasks-list-problems-opened", heightDp = 3600, steps = listOf("Standup prep", "Backup alerts", "Invoices").map { Step.Tap(it) }) {
        val standup = g.tasks.create("Standup prep", "Before standup, list what I did yesterday.", 60, trigger = TaskTrigger(TriggerSource.CALENDAR))
        ran(standup, Run(1_500, "Two reviews and the release notes."))
        g.tasks.setTriggerState(standup, TriggerState(health = TriggerHealth.NO_PERMISSION, message = "Locus can't read the calendar."))
        val mail = g.tasks.create("Invoices", "Summarise the invoice.", 60, trigger = TaskTrigger(TriggerSource.MAIL))
        ran(mail, Run(3_000, "Hetzner invoice: €8.21, due 20 Nov."))
        g.tasks.setTriggerState(mail, TriggerState(health = TriggerHealth.ERROR, message = "The mail server ended the connection.", checkedAt = now - 5 * MINUTE))
        val alerts = g.tasks.create("Backup alerts", "Say what failed.", 60, trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/homelab_alerts_7f3k"))
        ran(alerts, Run(1, "Failed: The disk on nas.local is full.", TaskRunOutcome.FAILED))
        g.tasks.setTriggerState(alerts, TriggerState(health = TriggerHealth.OFFLINE, message = "Couldn't reach ntfy.sh: no connection.", checkedAt = now - 10 * MINUTE))
        3
    }

    /** One of each: running, queued, coming up, waiting, stopped by the user, and paused. */
    @Test
    fun everyGroup() = show("tasks-list-every-group", heightDp = 1500) {
        g.taskWork.setRunNow(task("Price check", 360, now + 90 * MINUTE), RunNowStatus.RUNNING)
        g.taskWork.setRunNow(task("Release notes", 720, now + 90 * MINUTE), RunNowStatus.QUEUED)
        comingUp()
        task("Server check", 60, now - MINUTE, Run(61, ScheduledRun.TAKEN_OVER_SUMMARY, TaskRunOutcome.STOPPED))
        val alerts = g.tasks.create("Backup alerts", "Say what failed.", 60, trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/homelab_alerts_7f3k"))
        g.tasks.setTriggerState(alerts, TriggerState(health = TriggerHealth.OFFLINE, message = "Couldn't reach ntfy.sh: no connection.", checkedAt = now - 10 * MINUTE))
        val mail = g.tasks.create("Invoices", "Summarise the invoice.", 60, trigger = TaskTrigger(TriggerSource.MAIL))
        g.tasks.setTriggerState(mail, TriggerState(health = TriggerHealth.OK, checkedAt = now - 2 * MINUTE))
        ran(mail, Run(3_000, "Hetzner invoice: €8.21, due 20 Nov."))
        g.tasks.setEnabled(task("Flight prices", 1_440, null), false)
        8
    }

    /** A tablet or an unfolded phone. One screen alone is never wider than 840dp (docs/design/adaptive-layout.md). */
    @Test
    fun wide() = show("tasks-list-wide", heightDp = 800, variants = listOf(Variant.Light700, Variant.FoldSquare)) { comingUp(); failed(); 3 }

    /** A phone on its side: the small title, and New task as the list's last button. */
    @Test
    fun landscape() = show("tasks-list-landscape", heightDp = 360, variants = listOf(Variant.Light700)) { comingUp(); failed(); 3 }

    @Test
    @Config(qualifiers = "+ar-ldrtl")
    fun arabic() = show("tasks-list-arabic") { comingUp(); failed(); 3 }

    private companion object {
        const val MINUTE = 60_000L
    }
}
