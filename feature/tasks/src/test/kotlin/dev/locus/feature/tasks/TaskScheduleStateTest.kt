package dev.locus.feature.tasks

import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.data.tasks.ScheduleState
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import dev.locus.core.testing.FakeCalendarReader
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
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

/** The next run and the schedule's own run on a task's row. */
class TaskScheduleStateTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun TestScope.graph() = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))

    private fun TestScope.watch(g: TestGraph): TasksViewModel =
        host.add(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io)).also { it.uiState.launchIn(backgroundScope) }

    private fun TestScope.item(vm: TasksViewModel): TaskItem {
        advanceUntilIdle()
        return assertIs<TasksUiState.Ready>(vm.uiState.value).tasks.single()
    }

    @Test
    fun `a task has the time WorkManager gives its next run, and runs while its schedule does`() = runTest {
        try {
            val g = graph()
            val id = g.tasks.create("Weather", "Will it rain?", 60)
            val vm = watch(g)
            assertNull(item(vm).nextAt)
            g.taskWork.setSchedule(id, ScheduleState(nextAt = 5_000))
            assertEquals(5_000, item(vm).nextAt)
            assertNull(item(vm).active)
            g.taskWork.setSchedule(id, ScheduleState(running = true))
            assertEquals(RunNowStatus.RUNNING, item(vm).active)
            assertTrue(item(vm).running)
            assertFalse(item(vm).forEvent)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `an event task's checks are no runs, and one that is off has no next run`() = runTest {
        try {
            val g = graph()
            val id = g.tasks.create("Invoices", "Summarise it.", 60, trigger = TaskTrigger(TriggerSource.MAIL))
            g.taskWork.setSchedule(id, ScheduleState(running = true))
            assertNull(item(watch(g)).active)
            g.tasks.delete(id)
            val plain = g.tasks.create("Weather", "Will it rain?", 60)
            g.tasks.setEnabled(plain, false)
            g.taskWork.setSchedule(plain, ScheduleState(nextAt = 5_000))
            assertNull(item(watch(g)).nextAt)
        } finally {
            host.clear()
        }
    }
}
