package dev.locus.feature.tasks

import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.data.tasks.ScheduledRun
import dev.locus.core.llm.LlmErrorText
import dev.locus.core.llm.LlmErrorText.Kind
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerHealth
import dev.locus.core.model.TriggerSource
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where each task stands in the list, what counts as failed, and whether running it again can help. */
class TaskGroupsTest {
    private fun task(id: String, outcome: TaskRunOutcome? = null, summary: String? = null, ranAt: Long? = null) =
        ScheduledTask(id, id, "p", 60, enabled = true, lastRunAt = ranAt, lastSummary = summary, lastOutcome = outcome)

    private fun event(id: String, health: TriggerHealth) = task(id).copy(trigger = TaskTrigger(TriggerSource.CALENDAR), triggerHealth = health)

    private fun ids(items: List<TaskItem>) = items.map { it.task.id }

    @Test
    fun `every task is in one group, the latest failure and the soonest run first`() {
        val items = listOf(
            TaskItem(task("late"), nextAt = 900),
            TaskItem(task("unknown")),
            TaskItem(task("soon"), nextAt = 100),
            TaskItem(task("failed-before", TaskRunOutcome.FAILED, "Failed: x", ranAt = 10)),
            TaskItem(task("failed-last", TaskRunOutcome.FAILED, "Failed: x", ranAt = 20)),
            TaskItem(event("source-error", TriggerHealth.ERROR).copy(triggerCheckedAt = 15)),
            TaskItem(event("no-access", TriggerHealth.NO_PERMISSION)),
            TaskItem(event("not-set-up", TriggerHealth.NOT_SET_UP)),
            TaskItem(event("listening", TriggerHealth.OK)),
            TaskItem(event("offline", TriggerHealth.OFFLINE)),
            TaskItem(task("runs"), run = RunNowStatus.RUNNING),
            TaskItem(task("off").copy(enabled = false), nextAt = 1),
        )
        val g = TaskGroups.of(items)
        assertEquals(listOf("no-access", "not-set-up"), ids(g.needsYou))
        assertEquals(listOf("failed-last", "source-error", "failed-before"), ids(g.failed))
        assertEquals(listOf("runs"), ids(g.running))
        assertEquals(listOf("soon", "late", "unknown"), ids(g.comingUp))
        assertEquals(listOf("listening", "offline"), ids(g.waiting))
        assertEquals(listOf("off"), ids(g.paused))
        assertEquals(items.size, listOf(g.needsYou, g.failed, g.running, g.comingUp, g.waiting, g.paused).sumOf { it.size })
    }

    /** #668: it asks for another model while the one that is gone is still the one it runs on. */
    @Test
    fun `a task whose model is gone needs the user, until another model is set`() {
        val gone = task("t", TaskRunOutcome.FAILED, "Failed: OpenAI switched off GPT-4o on 14 January 2027. Its replacement is GPT-6 Luna.", ranAt = 10)
        fun model(id: String) = TaskModel(ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", id), id)
        fun groups(now: String) = TaskGroups.of(listOf(TaskItem(gone, lostModel = LostModel.of(gone, model(now)))))
        assertEquals(listOf("t"), ids(groups("gpt-4o").needsYou))
        assertEquals(listOf("t"), ids(groups("gpt-6-luna-2").failed))
        assertEquals(listOf("t"), ids(TaskGroups.of(listOf(TaskItem(gone.copy(enabled = false), lostModel = LostModel.of(gone, model("gpt-4o"))))).paused))
        assertEquals(null, LostModel.of(gone.copy(lastSummary = "Failed: No network."), model("gpt-4o")))
    }

    @Test
    fun `a failed task that runs again leaves the red surface, and one switched off is only paused`() {
        val failed = task("t", TaskRunOutcome.FAILED, "Failed: x", ranAt = 10)
        assertEquals(listOf("t"), ids(TaskGroups.of(listOf(TaskItem(failed, run = RunNowStatus.QUEUED))).running))
        assertEquals(listOf("t"), ids(TaskGroups.of(listOf(TaskItem(failed, scheduleRunning = true))).running))
        assertEquals(listOf("t"), ids(TaskGroups.of(listOf(TaskItem(failed.copy(enabled = false)))).paused))
        assertEquals(listOf("e"), ids(TaskGroups.of(listOf(TaskItem(event("e", TriggerHealth.NO_PERMISSION).copy(enabled = false)))).paused))
    }

    @Test
    fun `the running heading says waiting only while nothing has started, and paused says all only when it is all`() {
        val queued = TaskItem(task("a"), run = RunNowStatus.QUEUED)
        assertTrue(TaskGroups.of(listOf(queued)).onlyQueued)
        assertFalse(TaskGroups.of(listOf(queued, TaskItem(task("b"), run = RunNowStatus.RUNNING))).onlyQueued)
        assertFalse(TaskGroups.of(emptyList()).onlyQueued)
        val off = TaskItem(task("off").copy(enabled = false))
        assertTrue(TaskGroups.of(listOf(off)).allPaused)
        assertFalse(TaskGroups.of(listOf(off, TaskItem(task("on")))).allPaused)
        assertFalse(TaskGroups.of(emptyList()).allPaused)
    }

    @Test
    fun `a run the user ended isn't a failure, one the limit or Android ended is`() {
        fun stopped(why: String) = task("t", TaskRunOutcome.STOPPED, why, ranAt = 10)
        assertFalse(hasFailed(stopped(ScheduledRun.TAKEN_OVER_SUMMARY)))
        assertFalse(hasFailed(stopped(ScheduledRun.TURNED_OFF_SUMMARY)))
        assertTrue(hasFailed(stopped(ScheduledRun.INTERRUPTED_SUMMARY)))
        assertTrue(hasFailed(stopped("Stopped by Android (the time limit).")))
        assertFalse(hasFailed(task("t", TaskRunOutcome.DONE, "Fine", ranAt = 10)))
        assertFalse(hasFailed(task("t")))
    }

    @Test
    fun `the reason leaves out the word the label says already, and a failed check gives its own`() {
        assertEquals("OpenAI is overloaded.", failureReason(task("t", TaskRunOutcome.FAILED, "Failed: OpenAI is overloaded.")))
        assertEquals("It took longer than 8 minutes.", failureReason(task("t", TaskRunOutcome.STOPPED, "Stopped: it took longer than 8 minutes.")))
        assertEquals("Skyscanner blocked the request.", failureReason(task("t", TaskRunOutcome.FAILED, "Skyscanner blocked the request.")))
        assertNull(failureReason(task("t", TaskRunOutcome.FAILED, " ")))
        val check = event("e", TriggerHealth.ERROR).copy(triggerMessage = "ntfy.sh answered HTTP 500.", triggerCheckedAt = 7, lastRunAt = 3, lastOutcome = TaskRunOutcome.FAILED, lastSummary = "Failed: x")
        assertEquals("ntfy.sh answered HTTP 500.", failureReason(check))
        assertEquals(7, failedAt(check))
    }

    /** Every message a model run can fail with, so a new kind has to be decided here. */
    @Test
    fun `run again is offered first only when a new try can help`() {
        val helps = setOf(
            Kind.TIMED_OUT, Kind.RATE_LIMITED, Kind.INTERNAL_ERROR, Kind.BAD_GATEWAY, Kind.UNAVAILABLE, Kind.GATEWAY_TIMEOUT, Kind.GATEWAY_UNREACHABLE,
            Kind.GATEWAY_CONNECT_TIMEOUT, Kind.GATEWAY_MODEL_TIMEOUT, Kind.OVERLOADED, Kind.SERVER_ERROR, Kind.CHATGPT_USAGE_UNAVAILABLE, Kind.CHATGPT_OVERLOADED,
            Kind.CHATGPT_OVERLOADED_MESSAGE, Kind.CHATGPT_SERVER_ERROR, Kind.CHATGPT_TOO_MANY_REQUESTS, Kind.RESPONSE_FAILED_CODE, Kind.CHATGPT_PLAN_UNAVAILABLE_DETAIL,
            Kind.CHATGPT_PLAN_UNAVAILABLE, Kind.UNEXPLAINED, Kind.UNEXPLAINED_WITH_ID, Kind.REASONING_ONLY, Kind.EMPTY_REPLY, Kind.SCHEMA_FAILED, Kind.UNKNOWN_STOP,
        )
        // The status is one of their values: 400 here, tried with others below.
        val wrong = Kind.entries.filter { kind ->
            newTryCanHelp(failedWith(LlmErrorText(kind, listOf("OpenAI", "400", "words")).english)) != (kind in helps)
        }
        assertEquals(emptyList(), wrong)
    }

    private fun failedWith(message: String) = task("t", TaskRunOutcome.FAILED, "Failed: $message", ranAt = 10)

    @Test
    fun `the status decides for a message that says no more, and a stopped run can always go again`() {
        fun words(status: String) = newTryCanHelp(failedWith(LlmErrorText(Kind.PROVIDER_WORDS, listOf("OpenAI", status, "no")).english))
        assertEquals(listOf(true, true, true, true), listOf("408", "409", "429", "502").map(::words))
        assertEquals(listOf(false, false, false), listOf("400", "404", "422").map(::words))
        assertTrue(newTryCanHelp(failedWith("Skyscanner blocked the request.")))
        assertFalse(newTryCanHelp(failedWith("OpenAI has no API key. Add it in Settings → Models and network.")))
        assertFalse(newTryCanHelp(failedWith("The model declined this request.")))
        assertTrue(newTryCanHelp(task("t", TaskRunOutcome.STOPPED, "Stopped: HTTP 400", ranAt = 10)))
    }
}
