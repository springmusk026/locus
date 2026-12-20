package dev.locus.core.data.tasks

import androidx.work.WorkInfo
import androidx.work.workDataOf
import dev.locus.core.model.TaskRunOutcome
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Which run-now work answers a Run now (#673 review): WorkManager enqueues in the background, so the unique work can
 * still be the run before, finished and carrying its own report, when it is first looked at.
 */
class RunNowEndTest {
    private val ours = UUID.randomUUID()

    private fun info(id: UUID, state: WorkInfo.State, report: RunReport? = null) =
        WorkInfo(id, state, emptySet(), workDataOf(TaskWorker.KEY_RESULT to ScheduledRun.Result.DONE.name, *report?.toPairs().orEmpty()))

    @Test
    fun `the run before, still listed until the enqueue lands, isn't this run's end`() {
        val before = info(UUID.randomUUID(), WorkInfo.State.SUCCEEDED, RunReport(TaskRunOutcome.DONE, "Yesterday's answer", noNews = false, conversationId = "old-chat"))
        assertNull(runNowEnd(listOf(before), ours, landed = false))
        // Landed: the finished one was replaced by this request.
        assertNull(runNowEnd(listOf(info(ours, WorkInfo.State.ENQUEUED)), ours, landed = true))
        val mine = info(ours, WorkInfo.State.SUCCEEDED)
        assertSame(mine, runNowEnd(listOf(mine), ours, landed = false))
        assertSame(mine, runNowEnd(listOf(mine), ours, landed = true))
    }

    @Test
    fun `a request dropped because a run was already waiting or running is answered by that run`() {
        val kept = UUID.randomUUID()
        assertNull(runNowEnd(listOf(info(kept, WorkInfo.State.RUNNING)), ours, landed = true))
        val done = info(kept, WorkInfo.State.SUCCEEDED)
        assertSame(done, runNowEnd(listOf(done), ours, landed = true))
        // Before the enqueue is known to have landed, another finished work is never taken for this one.
        assertNull(runNowEnd(listOf(done), ours, landed = false))
    }

    @Test
    fun `the state read from a finished work's output carries its report, a running one's doesn't`() {
        val report = RunReport(TaskRunOutcome.DONE, "Dry all week.", noNews = true, conversationId = "c")
        val output = workDataOf(TaskWorker.KEY_RESULT to ScheduledRun.Result.DONE.name, *report.toPairs())
        assertEquals(RunNowState(RunNowStatus.DONE, report), runNowState(WorkInfo.State.SUCCEEDED, output))
        assertEquals(RunNowState(RunNowStatus.RUNNING), runNowState(WorkInfo.State.RUNNING, output))
    }
}
