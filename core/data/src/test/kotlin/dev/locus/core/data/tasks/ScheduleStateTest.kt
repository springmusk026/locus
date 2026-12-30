package dev.locus.core.data.tasks

import androidx.work.WorkInfo
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What Tasks shows as a task's next run, read from the works under its schedule's name. */
class ScheduleStateTest {
    private fun info(state: WorkInfo.State, next: Long = Long.MAX_VALUE) = WorkInfo(UUID.randomUUID(), state, emptySet(), nextScheduleTimeMillis = next)

    @Test
    fun `a waiting schedule says when it may start, a running one that it runs`() {
        assertEquals(ScheduleState(nextAt = 5_000), scheduleState(listOf(info(WorkInfo.State.ENQUEUED, 5_000))))
        assertEquals(ScheduleState(running = true), scheduleState(listOf(info(WorkInfo.State.RUNNING))))
        // A run at a time of day queues the next one under the same name before it ends.
        assertEquals(ScheduleState(running = true), scheduleState(listOf(info(WorkInfo.State.RUNNING), info(WorkInfo.State.ENQUEUED, 9_000))))
        assertEquals(ScheduleState(nextAt = 9_000), scheduleState(listOf(info(WorkInfo.State.SUCCEEDED), info(WorkInfo.State.ENQUEUED, 9_000))))
    }

    @Test
    fun `nothing waiting, or a work with no time yet, has no next run`() {
        assertNull(scheduleState(emptyList()))
        assertNull(scheduleState(listOf(info(WorkInfo.State.CANCELLED), info(WorkInfo.State.SUCCEEDED))))
        assertNull(scheduleState(listOf(info(WorkInfo.State.ENQUEUED))))
        assertNull(scheduleState(listOf(info(WorkInfo.State.BLOCKED, 9_000))))
    }
}
