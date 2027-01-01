package dev.locus.feature.tasks

import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.model.ModeNote
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.QuietHours
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import dev.locus.core.testing.FakeCalendarReader
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tasks' states, editing, and Run now followed from queued to how it ended. */
class TasksViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun TestScope.graph() = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))

    private suspend fun TestScope.ready(vm: TasksViewModel): TasksUiState.Ready {
        advanceUntilIdle()
        return vm.uiState.first { it is TasksUiState.Ready } as TasksUiState.Ready
    }

    @Test
    fun `starts loading, then shows no tasks, then the one created`() = runTest {
        try {
            val g = graph()
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            assertEquals(TasksUiState.Loading, vm.uiState.value)
            vm.uiState.launchIn(backgroundScope)
            assertEquals(emptyList(), ready(vm).tasks)

            vm.create(TaskDraft("Weather", "Will it rain?", 60, TaskConditions())).join()
            val item = ready(vm).tasks.single()
            assertEquals("Weather", item.task.title)
            assertNull(item.run)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `an edit saves and keeps a workflow's hidden plan`() = runTest {
        try {
            val g = graph()
            val note = "The user started their saved workflow “Digest”. <workflow_plan>{}</workflow_plan>"
            g.tasks.create("Digest", "Summarise the news" + ModeNote.wrap(note), 1_440)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val task = ready(vm).tasks.single().task

            // The sheet edits only the visible text.
            val draft = TaskDraft.of(task)
            assertEquals("Summarise the news", draft.prompt)
            vm.update(task.id, draft.copy(title = "Tech digest", prompt = "Summarise tech news", intervalMinutes = 10_080)).join()

            val edited = ready(vm).tasks.single().task
            assertEquals("Tech digest", edited.title)
            assertEquals(10_080, edited.intervalMinutes)
            assertEquals("Summarise tech news" + ModeNote.wrap(note), edited.prompt)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `run now shows queued and running, then says once how it ended, with its chat`() = runTest {
        try {
            val g = graph()
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val id = ready(vm).tasks.single().task.id
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)

            vm.runNow(id)
            assertEquals(RunNowStatus.QUEUED, ready(vm).tasks.single().run)
            assertTrue(ready(vm).tasks.single().running)

            g.taskWork.setRunNow(id, RunNowStatus.RUNNING)
            assertEquals(RunNowStatus.RUNNING, ready(vm).tasks.single().run)
            // A second tap while it runs doesn't follow it twice.
            vm.runNow(id)

            g.tasks.recordRun(id, "chat-9", "No rain.", TaskRunOutcome.DONE)
            g.taskWork.setRunNow(id, RunNowStatus.DONE)
            val item = ready(vm).tasks.single()
            // A finished run isn't shown as a run in progress; the row shows the last outcome instead.
            assertNull(item.run)
            assertEquals("chat-9", item.task.lastConversationId)
            advanceUntilIdle()
            assertEquals(listOf<TaskEvent>(TaskEvent.RunFinished("Weather", RunNowStatus.DONE, "chat-9")), events)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `cancelling a follow-up offers Undo, which plans it again`() = runTest {
        try {
            val g = graph()
            val set = g.followUps.add(g.conversations.create(null).id, System.currentTimeMillis() + 36 * 3_600_000L, "Look again", "Look it up.")
            val lock = dev.locus.core.data.lock.AppLock.forTest(g.settingsRepository, { true }, backgroundScope)
            val feed = dev.locus.core.data.tasks.FollowUpFeed(g.followUps, g.conversations, lock)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io, followUpFeed = feed))
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)

            vm.cancelFollowUp(set.id)
            advanceUntilIdle()
            assertEquals(listOf<TaskEvent>(TaskEvent.FollowUpCancelled(set.id)), events)
            assertTrue(g.followUpWork.waiting.isEmpty())

            vm.restoreFollowUp(set.id)
            advanceUntilIdle()
            assertEquals(setOf(set.id), g.followUpWork.waiting.keys)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `cancelling a one-off reminder offers Undo, which puts it back with its alarm (#555)`() = runTest {
        try {
            val g = graph()
            val one = g.reminders.add("Call the dentist", System.currentTimeMillis() + 3_600_000)
            val series = g.reminders.add("Water the plants", System.currentTimeMillis() + 7_200_000, repeat = dev.locus.core.model.ReminderRepeat(dev.locus.core.model.RepeatUnit.DAYS))
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)

            vm.cancelReminder(one.id)
            advanceUntilIdle()
            assertTrue(g.reminders.current().none { it.id == one.id })
            assertFalse(one.id in g.reminderAlarms.scheduled)
            val cancelled = assertIs<TaskEvent.ReminderCancelled>(events.single())
            assertEquals(one, cancelled.reminder)

            vm.restoreReminder(cancelled.reminder)
            advanceUntilIdle()
            assertEquals(one, g.reminders.current().single { it.id == one.id })
            assertEquals(one.at, g.reminderAlarms.scheduled[one.id])

            // A series is cancelled only after the screen asked; no Undo offer for it.
            events.clear()
            vm.cancelReminder(series.id)
            advanceUntilIdle()
            assertEquals(emptyList(), events)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `an old finished run isn't reported as the new one`() = runTest {
        try {
            val g = graph()
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val id = ready(vm).tasks.single().task.id
            // Yesterday's Run now failed, and WorkManager still has it.
            g.taskWork.setRunNow(id, RunNowStatus.FAILED)
            assertNull(ready(vm).tasks.single().run)
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)

            vm.runNow(id)
            advanceUntilIdle()
            assertEquals(emptyList(), events)
            g.taskWork.setRunNow(id, RunNowStatus.RUNNING)
            g.taskWork.setRunNow(id, RunNowStatus.SKIPPED)
            advanceUntilIdle()
            assertEquals(RunNowStatus.SKIPPED, (events.single() as TaskEvent.RunFinished).status)
        } finally {
            host.clear()
        }
    }

    /** The task's last run failed a minute ago and is unread; [id] is the task. */
    private suspend fun TestGraph.olderUnreadFailure(id: String) {
        val row = database.scheduledTaskDao.get(id)!!
        database.scheduledTaskDao.upsert(
            row.copy(lastRunAt = System.currentTimeMillis() - 60_000, lastConversationId = "old-chat", lastSummary = "Failed: timeout", lastOutcome = TaskRunOutcome.FAILED.name),
        )
    }

    @Test
    fun `run now's Open chat is the run that just ended, even a quiet one the row doesn't show (#673)`() = runTest {
        try {
            val g = graph()
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val id = ready(vm).tasks.single().task.id
            g.olderUnreadFailure(id)
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)

            vm.runNow(id)
            g.taskWork.setRunNow(id, RunNowStatus.RUNNING)
            // No news: the row keeps the unread failure and its chat.
            g.tasks.recordRun(id, "new-chat", "Dry all week.", TaskRunOutcome.DONE, noNews = true)
            g.taskWork.setRunNow(id, RunNowStatus.DONE, dev.locus.core.data.tasks.RunReport(TaskRunOutcome.DONE, "Dry all week.", noNews = true, conversationId = "new-chat"))
            advanceUntilIdle()

            assertEquals("old-chat", ready(vm).tasks.single().task.lastConversationId)
            assertEquals(listOf<TaskEvent>(TaskEvent.RunFinished("Weather", RunNowStatus.DONE, "new-chat")), events)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a run now cancelled before it started offers no older run's chat (#673)`() = runTest {
        try {
            val g = graph()
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val id = ready(vm).tasks.single().task.id
            g.olderUnreadFailure(id)
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)

            vm.runNow(id)
            advanceUntilIdle()
            // Turned off while it waited: the worker never ran and returned nothing.
            g.taskWork.setRunNow(id, RunNowStatus.FAILED)
            advanceUntilIdle()

            assertEquals(listOf<TaskEvent>(TaskEvent.RunFinished("Weather", RunNowStatus.FAILED, null)), events)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a second tap while the run is followed doesn't ask WorkManager again`() = runTest {
        try {
            val g = graph()
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val id = ready(vm).tasks.single().task.id

            vm.runNow(id)
            g.taskWork.setRunNow(id, RunNowStatus.RUNNING)
            vm.runNow(id)
            assertEquals(listOf(id), g.taskWork.runNowCalls)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a run now whose enqueue failed offers no chat, even one a scheduled run wrote meanwhile`() = runTest {
        try {
            val g = graph()
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val id = ready(vm).tasks.single().task.id
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)
            g.taskWork.enqueueFails = true
            // Due as it was tapped, the schedule's own run records its result: not this request's.
            vm.clock = { 0 }
            g.tasks.recordRun(id, "scheduled-chat", "Rain at 3 pm.", TaskRunOutcome.DONE)

            vm.runNow(id)
            advanceUntilIdle()
            assertEquals(listOf<TaskEvent>(TaskEvent.RunFinished("Weather", RunNowStatus.FAILED, null)), events)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `pause, resume and delete reach the schedule`() = runTest {
        try {
            val g = graph()
            g.tasks.create("Weather", "Will it rain?", 60)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val id = ready(vm).tasks.single().task.id

            vm.setEnabled(id, false).join()
            assertFalse(ready(vm).tasks.single().task.enabled)
            assertFalse(id in g.taskWork.scheduled)
            vm.setEnabled(id, true).join()
            assertTrue(id in g.taskWork.scheduled)
            vm.delete(id).join()
            assertEquals(emptyList(), ready(vm).tasks)
            assertFalse(id in g.taskWork.scheduled)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a task list that can't be read shows an error, and retry reads it again`() = runTest {
        try {
            val g = graph()
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            g.database.failTaskReads = true
            vm.retry()
            advanceUntilIdle()
            assertIs<TasksUiState.Error>(vm.uiState.value)

            g.database.failTaskReads = false
            vm.retry()
            assertEquals(emptyList(), ready(vm).tasks)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a draft needs a name and a prompt`() {
        assertFalse(TaskDraft().valid)
        assertFalse(TaskDraft(title = "W").valid)
        assertTrue(TaskDraft(title = "W", prompt = "p").valid)
        assertEquals(1_440, TaskDraft().intervalMinutes)
    }

    @Test
    fun `a trigger draft saves an event task, keeps its token out of the row, and reads back for editing`() = runTest {
        try {
            val g = graph()
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val draft = TaskDraft(
                "Backups", "Tell me what failed.", mode = StartMode.EVENT,
                trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/backups_4f9a", contains = "failed"),
                quietOn = true, quietFrom = "23:00", quietTo = "6:30", token = "tk_secret",
            )
            assertTrue(draft.valid)
            vm.create(draft).join()
            val task = ready(vm).tasks.single().task
            assertEquals(TriggerSource.NTFY, task.trigger?.source)
            assertEquals(QuietHours(23 * 60, 6 * 60 + 30), task.trigger?.quietHours)
            assertTrue(task.id in g.taskWork.watched)
            assertFalse("tk_secret" in g.database.scheduledTaskDao.get(task.id)!!.toString())

            val back = vm.draftOf(task)
            assertEquals(StartMode.EVENT, back.mode)
            assertTrue(back.hasToken)
            assertEquals("", back.token)
            assertEquals("23:00", back.quietFrom)
            assertFalse(back.tokenUnconfirmed)
            assertTrue(vm.draftOf(task.copy(tokenUnconfirmed = true)).tokenUnconfirmed)
            // Saving without typing a token keeps the saved one.
            assertNull(back.tokenToSave)
            assertEquals("", back.copy(clearToken = true).tokenToSave)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a trigger draft says what stops it saving`() {
        val base = TaskDraft("N", "P", mode = StartMode.EVENT, trigger = TaskTrigger(TriggerSource.NTFY))
        // The trigger's own check is core's English, shown as it is.
        assertEquals(UiText.Plain("Enter the topic's address, like https://ntfy.sh/a-long-secret-name."), base.problem)
        assertFalse(base.valid)
        assertEquals(UiText.Res(R.string.tasks_trigger_ntfy_needs_https), base.copy(trigger = base.trigger.copy(topicUrl = "http://ntfy.example.com/t")).problem)
        assertTrue(base.copy(trigger = base.trigger.copy(topicUrl = "http://192.168.1.20:8080/t")).valid)
        val quiet = base.copy(trigger = base.trigger.copy(topicUrl = "https://ntfy.sh/t"), quietOn = true, quietFrom = "late")
        assertEquals(UiText.Res(R.string.tasks_trigger_quiet_problem), quiet.problem)
        // On a schedule, the trigger's fields don't matter.
        assertTrue(base.copy(mode = StartMode.SCHEDULE).valid)
        assertNull(base.copy(mode = StartMode.SCHEDULE).toTrigger)
        val apps = TaskDraft("N", "P", mode = StartMode.EVENT, trigger = TaskTrigger(TriggerSource.APP), apps = "net.dinglisch.android.taskerm, com.llamalab.automate")
        assertEquals(listOf("net.dinglisch.android.taskerm", "com.llamalab.automate"), apps.toTrigger?.allowedApps)
    }

    @Test
    fun `a test event says whether it matched`() = runTest {
        try {
            val g = graph()
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)
            val id = g.tasks.create("Standup prep", "Prepare me.", 60, trigger = TaskTrigger(TriggerSource.CALENDAR, contains = "standup"))
            vm.sendTestEvent(id, "Standup prep", "Lunch").join()
            vm.sendTestEvent(id, "Standup prep", "Team standup").join()
            advanceUntilIdle()
            val (miss, hit) = events.filterIsInstance<TaskEvent.TestSent>()
            assertEquals(
                UiText.Res(R.string.tasks_test_unmatched_reason, "Standup prep", UiText.Res(R.string.tasks_mismatch_word, "standup")) to Tone.Caution,
                testSentMessage(miss),
            )
            assertEquals("it doesn't mention “standup”", miss.reason)
            assertEquals(UiText.Res(R.string.tasks_test_matched, "Standup prep") to Tone.Live, testSentMessage(hit))
            assertTrue(g.taskWork.fired.single().test)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `the morning digest runs daily from 7 and asks for the calendar only when it's off`() = runTest {
        try {
            val g = graph()
            val calendar = FakeCalendarReader(allowed = false)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, calendar, g.reminders, g.io))
            advanceUntilIdle()
            assertFalse(vm.setup.value.calendarAllowed)
            calendar.allowed = true
            calendar.names = listOf("Work")
            vm.refreshSetup()
            // The check reads the phone off the main thread.
            assertEquals(TasksViewModel.Setup(calendarAllowed = true, calendars = listOf("Work")), vm.setup.first { it.calendarAllowed })

            vm.zone = { java.time.ZoneOffset.UTC }
            val digest = TaskDraft.morningDigest(TaskConditions(), "Morning digest")
            assertEquals(1_440, digest.intervalMinutes)
            assertNull(digest.toTrigger)
            vm.create(digest).join()
            val id = g.taskWork.scheduled.keys.single()
            val delay = g.taskWork.initialDelays.getValue(id)
            assertTrue(delay in 1..86_400_000, "$delay")
            // The time itself goes to the schedule, so it holds through daylight saving.
            assertEquals(7 * 60, g.taskWork.timesOfDay[id])
        } finally {
            host.clear()
        }
    }

    @Test
    fun `editing a daily task on a plain period sets its time of day, and the row shows it`() = runTest {
        try {
            val g = graph()
            g.tasks.create("Morning digest", "Digest", 1_440)
            g.tasks.create("Feeds", "Anything new?", 360)
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val digest = ready(vm).tasks.single { it.task.title == "Morning digest" }
            assertNull(digest.timeOfDay)
            val draft = vm.draftOf(digest.task)
            assertNull(draft.firstRunAt)

            vm.update(digest.task.id, draft.copy(firstRunAt = 7 * 60)).join()
            assertEquals(7 * 60, g.taskWork.timesOfDay[digest.task.id])
            assertEquals(7 * 60, ready(vm).tasks.single { it.task.title == "Morning digest" }.timeOfDay)
            // The editor opens on that time now, and moves it.
            val again = vm.draftOf(ready(vm).tasks.single { it.task.title == "Morning digest" }.task)
            assertEquals(7 * 60, again.firstRunAt)
            vm.update(digest.task.id, again.copy(firstRunAt = 6 * 60 + 30)).join()
            assertEquals(6 * 60 + 30, ready(vm).tasks.single { it.task.title == "Morning digest" }.timeOfDay)

            // Every 6 hours has no time of day.
            val feeds = ready(vm).tasks.single { it.task.title == "Feeds" }
            assertNull(feeds.timeOfDay)
            assertNull(vm.draftOf(feeds.task).firstRunAt)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a template's first run waits for its time of day`() {
        assertEquals(9 * 3_600_000L, delayUntil(7 * 60, 1_440, java.time.ZonedDateTime.of(2026, 11, 5, 22, 0, 0, 0, java.time.ZoneOffset.UTC)))
    }

    /** A task whose last result ntfy refused, so it waits in the outbox; [ok] says whether ntfy answers now. */
    private suspend fun TestGraph.undelivered(ok: () -> Boolean): String {
        secrets.put(
            dev.locus.core.datastore.SecretStore.connectorSecret(dev.locus.core.agent.integrations.Integrations.ntfy.secret),
            "https://ntfy.example/results_4f9a",
        )
        val id = tasks.create("Weather", "Will it rain?", 60)
        tasks.recordRun(id, "chat-1", "Rain after 3 pm.", TaskRunOutcome.DONE)
        var first = true
        http = {
            val status = if (!first && ok()) HttpStatusCode.OK else HttpStatusCode.BadGateway
            first = false
            respond("", status)
        }
        tasks.deliver("chat-1", "Weather", "Rain after 3 pm.")
        return id
    }

    @Test
    fun `retry of an undelivered result says it was delivered, still failed, or waits for the network`() = runTest {
        try {
            val g = graph()
            var ok = true
            val id = g.undelivered { ok }
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            val waiting = ready(vm).tasks.single().delivery!!
            assertEquals(dev.locus.core.data.outbox.DeliveryState.QUEUED, waiting.state)
            assertEquals(listOf("ntfy"), waiting.channels)
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)

            // Offline: nothing is sent, the outbox waits for the network.
            g.online = false
            vm.retryDelivery(id)!!.join()
            advanceUntilIdle()
            assertEquals(TaskEvent.DeliveryRetried("Weather", dev.locus.core.data.outbox.RetryResult.Offline), events.last())

            // Online, ntfy still refusing: it says why.
            g.online = true
            ok = false
            vm.retryDelivery(id)!!.join()
            advanceUntilIdle()
            val failed = events.last() as TaskEvent.DeliveryRetried
            assertIs<dev.locus.core.data.outbox.RetryResult.Failed>(failed.result)
            assertEquals(Tone.Critical, deliveryRetryMessage(failed).second)

            ok = true
            vm.retryDelivery(id)!!.join()
            advanceUntilIdle()
            assertEquals(TaskEvent.DeliveryRetried("Weather", dev.locus.core.data.outbox.RetryResult.Delivered), events.last())
            assertEquals(dev.locus.core.data.outbox.DeliveryState.DELIVERED, ready(vm).tasks.single().delivery?.state)
            assertEquals(3, events.size)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a second tap on Retry while one is going sends nothing more`() = runTest {
        try {
            val g = graph()
            val id = g.undelivered { true }
            val vm = host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
            vm.uiState.launchIn(backgroundScope)
            ready(vm)
            val events = mutableListOf<TaskEvent>()
            backgroundScope.launchCollect(vm, events)
            val sends = { g.requests.count { it.url.host == "ntfy.example" } }
            val before = sends()

            val first = vm.retryDelivery(id)
            assertNull(vm.retryDelivery(id), "a retry is going")
            first!!.join()
            advanceUntilIdle()
            assertEquals(before + 1, sends())
            assertEquals(listOf<TaskEvent>(TaskEvent.DeliveryRetried("Weather", dev.locus.core.data.outbox.RetryResult.Delivered)), events)
            // Once it ended, Retry works again (nothing is left to send).
            vm.retryDelivery(id)!!.join()
            advanceUntilIdle()
            assertEquals(TaskEvent.DeliveryRetried("Weather", dev.locus.core.data.outbox.RetryResult.Nothing), events.last())
        } finally {
            host.clear()
        }
    }

    private fun CoroutineScope.launchCollect(vm: TasksViewModel, into: MutableList<TaskEvent>) =
        launch(main.dispatcher) { vm.eventFlow.collect { into += it } }
}
