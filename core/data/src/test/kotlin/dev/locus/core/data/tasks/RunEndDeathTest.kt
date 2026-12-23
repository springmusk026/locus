package dev.locus.core.data.tasks

import android.app.Application
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.workDataOf
import dev.locus.core.data.tasks.TaskWorkerFixture.Companion.MINUTE
import dev.locus.core.data.tasks.TaskWorkerFixture.Companion.TASK
import dev.locus.core.database.TriggerEventEntity
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TriggerDecision
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The process dies at each step after a run's answer arrived, and WorkManager runs the same occurrence again in a new
 * process (the same work id, attempt 1): the prompt is never sent twice (it costs money), the retry reports what the run
 * recorded, and a task at a time of day has exactly one next run waiting (docs/design/scheduled-runs.md, "Between the
 * answer and WorkManager's record"). The steps inside the run die from [ScheduledRun.run] itself, as a dead worker
 * would; the hand-off's from the worker.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class RunEndDeathTest(private val kind: Kind, private val step: Step) {
    private val context = RuntimeEnvironment.getApplication()

    enum class Kind { RUN_NOW, DAILY, PERIODIC, EVENT }

    enum class Step(val handOff: Boolean = false) {
        /** The run's end is in [RunRecords]; the task row isn't written. */
        RECORD_ENDED,

        /** The task row and the event have it, and the worker's report; nothing is notified or delivered. */
        TASK_ROW,

        /** The task is released; the retention prune, the notification and Needs you never come. */
        RELEASED,

        /** The next daily run's time is recorded, and not enqueued. */
        SLOT(handOff = true),

        /** The next daily run is enqueued. */
        ENQUEUED(handOff = true),

        /** The worker returned, and WorkManager never wrote its result down. */
        RETURNED,
    }

    /** The process going away: no catch in the run sees it, as none would. */
    private class ProcessDeath : Error("the process died here")

    @Test
    fun `the retry sends nothing, reports the run and leaves one next run`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.clock = { NOW.toEpochMilli() }
        f.zone = ZoneOffset.UTC
        f.task(interval = if (kind == Kind.DAILY) TaskTiming.DAY_MINUTES else 60)
        if (kind == Kind.EVENT) f.graph.database.triggerEventDao.insert(TriggerEventEntity(EVENT, TASK, "NTFY", 0, "ntfy: disk", "disk is full", TriggerDecision.FIRED.name))
        // One answer: a second prompt would fail the run loudly, and is counted.
        f.graph.script(ScriptedProvider.text("Plan: buy milk."))
        val (input, id) = when (kind) {
            Kind.DAILY -> f.enqueuedDaily(DUE.toEpochMilli(), NOW.toEpochMilli())
            Kind.EVENT -> workDataOf(TaskWorker.KEY_TASK_ID to TASK, TaskWorker.KEY_EVENT_ID to EVENT) to UUID.randomUUID()
            else -> workDataOf(TaskWorker.KEY_TASK_ID to TASK) to UUID.randomUUID()
        }
        val tags = when (kind) {
            Kind.RUN_NOW -> listOf(TaskWorker.TAG_RUN_NOW)
            Kind.EVENT -> listOf(TaskWorker.TAG_EVENT)
            else -> emptyList()
        }

        dieAt(f, input, tags, id)
        // What the run was: its answer, in the one chat it made.
        val recorded = RunReport(TaskRunOutcome.DONE, "Plan: buy milk.", noNews = false, conversationId = f.graph.database.conversationRows.single().id)

        // WorkManager runs the same occurrence again, unless the hand-off's REPLACE already took its row.
        val left = kind != Kind.DAILY || WorkManager.getInstance(context).getWorkInfoById(id).get() != null
        if (kind == Kind.DAILY && (step == Step.ENQUEUED || step == Step.RETURNED)) assertFalse(left, "nothing is left to retry the run")
        val retry = if (left) f.worker(input, tags, id, attempt = 1, run = f.newRun()).doWork() else null

        assertEquals(1, f.prompts(), "the prompt went out once")
        if (retry != null) {
            assertTrue(retry is ListenableWorker.Result.Success, retry.toString())
            assertEquals(recorded, RunReport.from(retry.outputData), "the retry reports what the run recorded")
        }
        val row = f.graph.database.scheduledTaskDao.get(TASK)!!
        assertEquals(recorded.conversationId, row.lastConversationId)
        assertEquals("Plan: buy milk.", row.lastSummary)
        assertNull(row.runWorkId, "released")
        if (kind == Kind.EVENT) assertEquals(TaskRunOutcome.DONE.name, f.graph.database.triggerEventRows.single().outcome)
        if (kind == Kind.DAILY) {
            val next = f.waiting().single()
            assertEquals(NEXT.toEpochMilli(), TaskTimes(context).planned(TASK))
            assertEquals(NEXT.toEpochMilli() - NOW.toEpochMilli(), next.initialDelayMillis, "the slot's run, tomorrow at 08:00")
        } else {
            assertEquals(emptyList(), f.waiting(), "nothing is enqueued under the schedule's name")
        }
    }

    /** The first attempt, up to [step], where the process dies. */
    private suspend fun dieAt(f: TaskWorkerFixture, input: androidx.work.Data, tags: List<String>, id: UUID) {
        when {
            step == Step.RETURNED -> assertTrue(f.worker(input, tags, id).doWork() is ListenableWorker.Result.Success)
            step.handOff -> {
                if (step == Step.SLOT) f.work.keeper.afterSlot = { throw ProcessDeath() } else f.work.keeper.afterEnqueue = { throw ProcessDeath() }
                assertFailsWith<ProcessDeath> { f.worker(input, tags, id).doWork() }
                f.work.keeper.afterSlot = {}
                f.work.keeper.afterEnqueue = {}
            }
            else -> {
                val run = f.newRun()
                when (step) {
                    Step.RECORD_ENDED -> run.betweenWrites = { throw ProcessDeath() }
                    Step.TASK_ROW -> run.afterRecord = { throw ProcessDeath() }
                    else -> run.afterRelease = { throw ProcessDeath() }
                }
                assertFailsWith<ProcessDeath> {
                    run.run(TASK, id.toString(), runNow = kind == Kind.RUN_NOW, stopReason = { 0 }, notify = { _, _, _ -> }, eventId = EVENT.takeIf { kind == Kind.EVENT })
                }
            }
        }
    }

    companion object {
        /** Tuesday 10 March 2026, half a minute after the 08:00 run was due, in UTC. */
        val NOW: Instant = Instant.parse("2026-03-10T08:00:30Z")
        val DUE: Instant = Instant.parse("2026-03-10T08:00:00Z")
        val NEXT: Instant = Instant.parse("2026-03-11T08:00:00Z")
        const val EVENT = "e1"

        /** Every kind of run at every step; only a run at a time of day ([MINUTE] each day) has a hand-off. */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} dies after {1}")
        fun cases(): List<Array<Any>> = Kind.entries.flatMap { k -> Step.entries.filter { k == Kind.DAILY || !it.handOff }.map { arrayOf<Any>(k, it) } }
    }
}
