package dev.locus.core.data.tasks

import androidx.work.WorkInfo
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.database.TriggerEventEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TriggerDecision
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A scheduled run records how it ended and notifies, even when Android stops it, and a retried
 * worker never sends the prompt twice.
 */
class ScheduledRunTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val run: ScheduledRun) {
        val notified = mutableListOf<Pair<String, String>>()

        /** The chat each notification opens. */
        val chats = mutableListOf<String>()

        /** Completed when a chat request arrives; a reply waits for [release] when it's set. */
        val asked = CompletableDeferred<Unit>()
        var release: CompletableDeferred<Unit>? = null

        fun chatRequests() = graph.requests.count { it.url.host == "llm.test" }

        suspend fun task() = graph.database.scheduledTaskDao.get(TASK)!!

        /** Leaves [marker] on the task, as a run that claimed it (and, with a chat, sent its prompt) would. */
        suspend fun mark(marker: RunMarker) = graph.database.scheduledTaskDao.upsert(
            task().copy(runWorkId = marker.workId, runConversationId = marker.conversationId.ifEmpty { null }, runStartedAt = marker.startedAt),
        )

        suspend fun go(workId: String, reason: Int = WorkInfo.STOP_REASON_UNKNOWN) =
            run.run(TASK, workId, runNow = false, stopReason = { reason }, notify = { t, x, chat -> notified += dev.locus.core.data.EnglishResources.render(t) to x; chats += chat })
    }

    private suspend fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, settings)
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, null, null, null))
        val f = Fixture(g, ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets))
        g.http = { request ->
            if (request.url.host == "llm.test") {
                f.asked.complete(Unit)
                f.release?.await()
                respond(ScriptedProvider.text("No rain today."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        return f
    }

    @Test
    fun `a finished run records its answer, notifies and clears the marker`() = runTest {
        val f = fixture()
        assertEquals(ScheduledRun.Result.DONE, f.go("w1"))
        val task = f.task()
        assertEquals(TaskRunOutcome.DONE.name, task.lastOutcome)
        assertEquals("No rain today.", task.lastSummary)
        assertNull(task.runWorkId)
        // The answer, then the run's task receipt in one line (the scripted provider has no price).
        val (title, text) = f.notified.single()
        assertEquals("Weather", title)
        val (answer, receipt) = text.lines()
        assertEquals("No rain today.", answer)
        assertTrue(receipt.startsWith("Done · ") && receipt.endsWith(" · cost unknown"), receipt)
        val record = f.graph.database.taskRunRows.single()
        assertEquals(task.lastConversationId, record.conversationId)
        assertEquals("done", record.outcome)
        // The notification opens the chat the run happened in.
        assertEquals(listOf(record.conversationId), f.chats)
        // The receipt is for the user only: nothing of it is in the chat the model reads.
        assertTrue(f.graph.conversations.history(record.conversationId).none { "cost unknown" in it.text })
        // The next period of the same periodic work is a new run.
        f.go("w1")
        assertEquals(2, f.chatRequests())
    }

    @Test
    fun `stopped by Android, the stop is recorded and notified, and the retry doesn't send the prompt again`() = runTest {
        val f = fixture()
        f.release = CompletableDeferred()
        val first = async { runCatching { f.go("w1", WorkInfo.STOP_REASON_QUOTA) } }
        f.asked.await()
        first.cancel()
        first.join()

        val stopped = f.task()
        assertEquals(TaskRunOutcome.STOPPED.name, stopped.lastOutcome)
        assertTrue(stopped.lastSummary!!.startsWith("Stopped by Android (background work quota used up)"), stopped.lastSummary)
        assertEquals(listOf("Weather: stopped"), f.notified.map { it.first })
        assertEquals(listOf(stopped.lastConversationId), f.chats)
        assertEquals("w1", stopped.runWorkId)

        // WorkManager retries the stopped worker: it finds its own marker and sends nothing.
        f.release!!.complete(Unit)
        assertEquals(ScheduledRun.Result.SKIPPED, f.go("w1"))
        assertEquals(1, f.chatRequests())
        assertNull(f.task().runWorkId)
        assertEquals(1, f.notified.size)
    }

    @Test
    fun `turned off while it runs, without a stop reason from Android, it's recorded as turned off`() = runTest {
        // #531: below Android 12 a worker's stop reason is always unknown, so pausing a task was reported as
        // "Stopped by Android" with a notification, and the marker kept a Run now within 15 minutes out.
        val f = fixture()
        f.release = CompletableDeferred()
        val first = async { runCatching { f.go("w1", WorkInfo.STOP_REASON_UNKNOWN) } }
        f.asked.await()
        f.graph.database.scheduledTaskDao.setEnabled(TASK, false)
        first.cancel()
        first.join()

        val task = f.task()
        assertEquals("Stopped: the task was turned off.", task.lastSummary)
        assertNull(task.runWorkId)
        assertTrue(f.notified.isEmpty(), f.notified.toString())
    }

    @Test
    fun `deleted while it runs, nothing is notified`() = runTest {
        val f = fixture()
        f.release = CompletableDeferred()
        val first = async { runCatching { f.go("w1", WorkInfo.STOP_REASON_UNKNOWN) } }
        f.asked.await()
        f.graph.database.scheduledTaskDao.delete(TASK)
        first.cancel()
        first.join()
        assertTrue(f.notified.isEmpty(), f.notified.toString())
    }

    @Test
    fun `a run stopped by Android while it sends its result to other devices stays done, and its retry sends nothing`() = runTest {
        // #531: ReachMe's runCatching swallowed the cancellation; the next suspend call then threw it into the
        // stop handler, which recorded a finished run as "Stopped by Android" after it was recorded as done.
        val f = fixture()
        f.graph.secrets.put(dev.locus.core.datastore.SecretStore.connectorSecret(dev.locus.core.agent.integrations.Integrations.ntfy.secret), "https://ntfy.example/results_4f9a")
        val sending = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val llm = f.graph.http
        f.graph.http = { request ->
            if (request.url.host == "ntfy.example") {
                sending.complete(Unit)
                never.await()
            }
            llm(request)
        }
        val first = async { runCatching { f.go("w1", WorkInfo.STOP_REASON_QUOTA) } }
        sending.await()
        first.cancel()
        first.join()

        val task = f.task()
        assertEquals(TaskRunOutcome.DONE.name, task.lastOutcome)
        assertEquals("No rain today.", task.lastSummary)
        assertEquals(listOf("Weather"), f.notified.map { it.first })
        // WorkManager runs a stopped worker again: the marker it kept says the prompt went out and the run is
        // recorded, so the retry ends without asking the model again or recording anything twice.
        assertEquals("w1", task.runWorkId)
        never.complete(Unit)
        assertEquals(ScheduledRun.Result.SKIPPED, f.go("w1"))
        assertEquals(1, f.chatRequests())
        assertNull(f.task().runWorkId)
        assertEquals(TaskRunOutcome.DONE.name, f.task().lastOutcome)
        assertEquals(1, f.notified.size)
    }

    @Test
    fun `a retry after the process died records the stop once and never re-sends`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(ScriptedProvider.config.id).id
        f.mark(RunMarker("w1", chat, startedAt = 0))

        assertEquals(ScheduledRun.Result.SKIPPED, f.go("w1"))
        assertEquals(0, f.chatRequests())
        val task = f.task()
        assertEquals(TaskRunOutcome.STOPPED.name, task.lastOutcome)
        assertEquals(chat, task.lastConversationId)
        assertTrue(task.lastSummary!!.contains("Locus was closed"))
        assertNull(task.runWorkId)
        assertEquals(listOf("Weather: stopped"), f.notified.map { it.first })
        // Its notification opens the interrupted run's chat.
        assertEquals(listOf(chat), f.chats)
    }

    @Test
    fun `a run past the budget stops itself and says so`() = runTest {
        val f = fixture()
        f.run.budget = 2.minutes
        f.release = CompletableDeferred()
        assertEquals(ScheduledRun.Result.DONE, f.go("w1"))
        val task = f.task()
        assertEquals(TaskRunOutcome.STOPPED.name, task.lastOutcome)
        assertTrue(task.lastSummary!!.contains("longer than 2 minutes"), task.lastSummary)
        assertNull(task.runWorkId)
        assertEquals(listOf("Weather: stopped"), f.notified.map { it.first })
        // The receipt says it was stopped, not by the user.
        assertEquals("stopped", f.graph.database.taskRunRows.single().outcome)
        assertEquals("it reached the time limit for a scheduled run", f.graph.database.taskRunRows.single().detail)
        assertTrue(f.notified.single().second.lines().last().startsWith("Stopped · "), f.notified.single().second)
    }

    @Test
    fun `a run that fails is recorded as failed`() = runTest {
        val f = fixture()
        f.graph.settingsStore.updateData { it.copy(providers = emptyList(), defaultProviderId = null) }
        assertEquals(ScheduledRun.Result.FAILED, f.go("w1"))
        val task = f.task()
        assertEquals(TaskRunOutcome.FAILED.name, task.lastOutcome)
        assertTrue(task.lastSummary!!.startsWith("Failed:"), task.lastSummary)
        assertEquals(listOf("Weather: failed"), f.notified.map { it.first })
        val record = f.graph.database.taskRunRows.single()
        assertEquals("failed", record.outcome)
        assertEquals("Add a model provider in Settings → Models and network first.", record.detail)
        assertTrue(f.notified.single().second.lines().last().startsWith("Failed · "), f.notified.single().second)
    }

    @Test
    fun `another run in flight is left alone, a stale one is closed`() = runTest {
        val f = fixture()
        val now = System.currentTimeMillis()
        f.run.clock = { now }
        f.mark(RunMarker("other", "c", startedAt = now - 60_000))
        assertEquals(ScheduledRun.Result.SKIPPED, f.go("w1"))
        assertEquals(0, f.chatRequests())

        f.mark(RunMarker("other", "c", startedAt = now - ScheduledRun.MARKER_STALE.inWholeMilliseconds))
        assertEquals(ScheduledRun.Result.DONE, f.go("w1"))
        assertEquals(1, f.chatRequests())
        assertNull(f.task().runWorkId)
    }

    @Test
    fun `a scheduled workflow sends its goal with the plan as a note, once`() = runTest {
        val f = fixture()
        val workflow = dev.locus.core.model.Workflow(id = "weather", name = "Weather", goal = "Will it rain in {city}?",
            parameters = listOf(dev.locus.core.model.WorkflowParam("city")), tools = listOf("weather"))
        val rendered = dev.locus.core.agent.workflow.WorkflowRender.render(workflow, mapOf("city" to "Kathmandu"))
        f.graph.database.scheduledTaskDao.upsert(f.task().copy(prompt = dev.locus.core.agent.workflow.WorkflowRender.stored(rendered)))
        assertEquals(ScheduledRun.Result.DONE, f.go("w1"))
        val chat = f.task().lastConversationId!!
        val first = f.graph.conversations.history(chat).first()
        // The bubble (and what the reviewer trusts) is the goal; the plan is a note the active-plan rule finds.
        assertTrue(first.userText.startsWith("Will it rain in Kathmandu?"), first.userText)
        assertTrue("workflow_plan" !in first.userText)
        assertEquals("weather", dev.locus.core.agent.workflow.WorkflowRender.active(f.graph.conversations.history(chat))?.id)
        assertEquals(1, f.chatRequests())
    }

    private suspend fun Fixture.event(id: String = "e1") =
        graph.database.triggerEventDao.insert(TriggerEventEntity(id, TASK, "NTFY", 0, "ntfy: disk", "disk is full", TriggerDecision.FIRED.name))

    private suspend fun Fixture.goEvent(workId: String, eventId: String, reason: Int = WorkInfo.STOP_REASON_UNKNOWN) =
        run.run(
            TASK, workId, runNow = false, stopReason = { reason }, eventId = eventId,
            notify = { t, x, chat -> notified += dev.locus.core.data.EnglishResources.render(t) to x; chats += chat },
        )

    @Test
    fun `an unknown task fails, a paused one is skipped unless it is run now`() = runTest {
        val f = fixture()
        assertEquals(ScheduledRun.Result.FAILED, f.run.run("nope", "w1", runNow = false, stopReason = { 0 }, notify = { _, _, _ -> }))
        assertEquals(0, f.chatRequests())

        f.graph.database.scheduledTaskDao.setEnabled(TASK, false)
        assertEquals(ScheduledRun.Result.SKIPPED, f.go("w1"))
        assertEquals(0, f.chatRequests())
        assertNull(f.task().runWorkId)
        assertTrue(f.notified.isEmpty(), f.notified.toString())

        val now = f.run.run(TASK, "w2", runNow = true, stopReason = { 0 }, notify = { t, x, chat -> f.notified += dev.locus.core.data.EnglishResources.render(t) to x; f.chats += chat })
        assertEquals(ScheduledRun.Result.DONE, now)
        assertEquals(1, f.chatRequests())
        assertEquals(1, f.notified.size)
    }

    @Test
    fun `an event that is gone is skipped, a paused or busy task records why the event did not run`() = runTest {
        val f = fixture()
        assertEquals(ScheduledRun.Result.SKIPPED, f.goEvent("w1", "missing"))
        assertEquals(0, f.chatRequests())
        assertNull(f.task().runWorkId)

        f.event("e1")
        f.graph.database.scheduledTaskDao.setEnabled(TASK, false)
        assertEquals(ScheduledRun.Result.SKIPPED, f.goEvent("w1", "e1"))
        val paused = f.graph.database.triggerEventRows.single { it.id == "e1" }
        assertEquals(TriggerDecision.DISABLED.name, paused.decision)
        assertEquals("The task was paused before the run started.", paused.detail)

        f.graph.database.scheduledTaskDao.setEnabled(TASK, true)
        val now = System.currentTimeMillis()
        f.run.clock = { now }
        f.mark(RunMarker("other", "c", startedAt = now - 60_000))
        f.event("e2")
        assertEquals(ScheduledRun.Result.SKIPPED, f.goEvent("w1", "e2"))
        val busy = f.graph.database.triggerEventRows.single { it.id == "e2" }
        assertEquals(TriggerDecision.BUSY.name, busy.decision)
        assertEquals("Another run of this task was still going.", busy.detail)

        // A claim lost to another start (the check passed, the claim didn't) says the same.
        f.graph.tasks.clearMarker(TASK, "other")
        f.run.beforeClaim = { f.mark(RunMarker("rival", "", startedAt = now)) }
        f.event("e3")
        assertEquals(ScheduledRun.Result.SKIPPED, f.goEvent("w1", "e3"))
        assertEquals(TriggerDecision.BUSY.name, f.graph.database.triggerEventRows.single { it.id == "e3" }.decision)
        assertEquals("rival", f.task().runWorkId)
        assertEquals(0, f.chatRequests())
    }

    @Test
    fun `an event's run records its chat and outcome on the event, and an app that started it taints the run`() = runTest {
        val f = fixture()
        f.event("e1")
        assertEquals(ScheduledRun.Result.DONE, f.goEvent("w1", "e1"))
        val row = f.graph.database.triggerEventRows.single()
        assertEquals(f.task().lastConversationId, row.conversationId)
        assertEquals(TaskRunOutcome.DONE.name, row.outcome)
        assertEquals("No rain today.", row.detail)
        assertTrue(f.graph.conversations.get(row.conversationId!!)!!.title.startsWith("Event: Weather"))
        assertEquals(1, f.notified.size)

        val fromApp = f.run.run(TASK, "w2", runNow = false, stopReason = { 0 }, fromApp = "com.example.caller", notify = { _, _, _ -> })
        assertEquals(ScheduledRun.Result.DONE, fromApp)
        val chat = f.task().lastConversationId!!
        assertTrue(f.graph.conversations.get(chat)!!.title.startsWith("Scheduled: Weather"))
        assertEquals("com.example.caller", dev.locus.core.model.ModeNote.externalApp(f.graph.conversations.history(chat).first()))
    }

    @Test
    fun `stopped by Android during an event's run is worded without a next time, on the task and the event`() = runTest {
        val f = fixture()
        f.event("e1")
        f.release = CompletableDeferred()
        val first = async { runCatching { f.goEvent("w1", "e1", WorkInfo.STOP_REASON_QUOTA) } }
        f.asked.await()
        first.cancel()
        first.join()

        val summary = "Stopped by Android (background work quota used up). The chat has what it found so far."
        assertEquals(summary, f.task().lastSummary)
        val row = f.graph.database.triggerEventRows.single()
        assertEquals(TaskRunOutcome.STOPPED.name, row.outcome)
        assertEquals(summary, row.detail)
        assertEquals(listOf("Weather: stopped"), f.notified.map { it.first })
        assertEquals("w1", f.task().runWorkId)
    }

    @Test
    fun `an event's run cancelled by the app records the turn-off on the event and frees the task`() = runTest {
        val f = fixture()
        f.event("e1")
        f.release = CompletableDeferred()
        val first = async { runCatching { f.goEvent("w1", "e1", WorkInfo.STOP_REASON_CANCELLED_BY_APP) } }
        f.asked.await()
        first.cancel()
        first.join()

        assertEquals("Stopped: the task was turned off.", f.task().lastSummary)
        assertEquals("Stopped: the task was turned off.", f.graph.database.triggerEventRows.single().detail)
        assertEquals(TaskRunOutcome.STOPPED.name, f.graph.database.triggerEventRows.single().outcome)
        assertNull(f.task().runWorkId)
        assertTrue(f.notified.isEmpty(), f.notified.toString())
    }

    @Test
    fun `a run turned off while its result goes out stays done and frees the task`() = runTest {
        val f = fixture()
        f.graph.secrets.put(dev.locus.core.datastore.SecretStore.connectorSecret(dev.locus.core.agent.integrations.Integrations.ntfy.secret), "https://ntfy.example/results_4f9a")
        val sending = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val llm = f.graph.http
        f.graph.http = { request ->
            if (request.url.host == "ntfy.example") {
                sending.complete(Unit)
                never.await()
            }
            llm(request)
        }
        val first = async { runCatching { f.go("w1", WorkInfo.STOP_REASON_UNKNOWN) } }
        sending.await()
        f.graph.database.scheduledTaskDao.setEnabled(TASK, false)
        first.cancel()
        first.join()

        val task = f.task()
        assertEquals(TaskRunOutcome.DONE.name, task.lastOutcome)
        assertEquals("No rain today.", task.lastSummary)
        assertNull(task.runWorkId)
        assertEquals(1, f.notified.size)
    }

    @Test
    fun `decideStart and stop reasons`() {
        assertEquals(RunStart.Send, decideStart(null, "w", 0))
        val mine = RunMarker("w", "c", 0)
        assertEquals(RunStart.AlreadySent(mine), decideStart(mine, "w", Long.MAX_VALUE))
        // Its own claim without a chat: it died before sending anything, so it may go again.
        assertEquals(RunStart.Send, decideStart(RunMarker("w", "", 0), "w", 1))
        assertEquals(RunStart.Busy, decideStart(RunMarker("x", "c", 1_000), "w", 2_000))
        // Another run's fresh claim counts even before it has a chat.
        assertEquals(RunStart.Busy, decideStart(RunMarker("x", "", 1_000), "w", 2_000))
        val stale = RunMarker("x", "c", 0)
        assertEquals(RunStart.Send, decideStart(stale, "w", ScheduledRun.MARKER_STALE.inWholeMilliseconds))
        assertEquals("network lost", stopReasonText(WorkInfo.STOP_REASON_CONSTRAINT_CONNECTIVITY))
        assertEquals("time limit for background work", stopReasonText(WorkInfo.STOP_REASON_TIMEOUT))
        assertEquals("reason unknown", stopReasonText(12345))
        assertTrue(ScheduledRun.RUN_BUDGET < 10.minutes)
    }

    /**
     * Starts the schedule's worker and a Run now worker on two real threads, both held at
     * [ScheduledRun.beforeClaim] until each has looked at the marker and found the task free: the window
     * in which, before the atomic claim, both went on to send the prompt. Both then wait at
     * [ScheduledRun.afterClaim] until each has tried to claim, so the winner can't finish and free the task
     * before the other start's claim: the two starts really overlap in every round.
     */
    private suspend fun race(f: Fixture, periodic: String, once: String): List<ScheduledRun.Result> {
        val barrier = CyclicBarrier(2)
        f.run.beforeClaim = { runInterruptible { barrier.await(10, TimeUnit.SECONDS) } }
        val claimed = CyclicBarrier(2)
        f.run.afterClaim = { runInterruptible { claimed.await(10, TimeUnit.SECONDS) } }
        return withContext(Dispatchers.IO) {
            listOf(
                async { f.run.run(TASK, periodic, runNow = false, stopReason = { 0 }, notify = { t, x, _ -> synchronized(f) { f.notified += dev.locus.core.data.EnglishResources.render(t) to x } }) },
                async { f.run.run(TASK, once, runNow = true, stopReason = { 0 }, notify = { t, x, _ -> synchronized(f) { f.notified += dev.locus.core.data.EnglishResources.render(t) to x } }) },
            ).awaitAll()
        }.also { f.run.beforeClaim = {}; f.run.afterClaim = {} }
    }

    @Test
    fun `the schedule and Run now starting together run the task once`() = runTest {
        val f = fixture()
        repeat(10) { round ->
            val results = race(f, periodic = "periodic-$round", once = "once-$round")
            assertEquals(listOf(ScheduledRun.Result.DONE, ScheduledRun.Result.SKIPPED), results.sortedBy { it.ordinal }, "round $round")
            assertEquals(round + 1, f.chatRequests(), "round $round: one prompt sent")
            assertEquals(round + 1, f.notified.size, "round $round: one notification")
            assertNull(f.task().runWorkId, "round $round: the winner released the task")
        }
        // Each round made one chat: the loser never created one.
        assertEquals(10, f.graph.database.conversationDao.observeAll().first().size)
    }

    @Test
    fun `two starts racing to replace a stale marker run the task once`() = runTest {
        val f = fixture()
        val now = System.currentTimeMillis()
        f.run.clock = { now }
        val dead = f.graph.conversations.create(ScriptedProvider.config.id).id
        f.mark(RunMarker("dead", dead, startedAt = now - ScheduledRun.MARKER_STALE.inWholeMilliseconds - 1))

        val results = race(f, periodic = "periodic", once = "once")
        assertEquals(listOf(ScheduledRun.Result.DONE, ScheduledRun.Result.SKIPPED), results.sortedBy { it.ordinal })
        assertEquals(1, f.chatRequests())
        // The winner recorded its answer after closing the dead run.
        assertEquals(TaskRunOutcome.DONE.name, f.task().lastOutcome)
        assertNull(f.task().runWorkId)
    }

    @Test
    fun `a run releases only its own claim`() = runTest {
        val f = fixture()
        val now = System.currentTimeMillis()
        assertTrue(f.graph.tasks.claim(TASK, "a", now) != null)
        assertNull(f.graph.tasks.claim(TASK, "b", now), "a fresh claim holds the task")
        f.graph.tasks.clearMarker(TASK, "b")
        assertEquals("a", f.task().runWorkId, "b can't release a's claim")
        assertTrue(f.graph.tasks.markSent(TASK, "a", "chat"))
        assertFalse(f.graph.tasks.markSent(TASK, "b", "chat"))
        // Editing or recording a run while it's claimed leaves the claim alone.
        f.graph.tasks.setEnabled(TASK, false)
        f.graph.tasks.recordRun(TASK, "chat", "x")
        assertEquals("a", f.task().runWorkId)
        assertEquals("chat", f.task().runConversationId)
        f.graph.tasks.clearMarker(TASK, "a")
        assertNull(f.task().runWorkId)
    }

    private companion object {
        const val TASK = "t1"
    }

    /** A run that answers [answer], with ntfy set up; returns what reached ntfy. */
    private suspend fun TestScope.channelRun(answer: String, event: Boolean): Pair<Fixture, List<String>> {
        val f = fixture()
        f.graph.secrets.put(dev.locus.core.datastore.SecretStore.connectorSecret(dev.locus.core.agent.integrations.Integrations.ntfy.secret), "https://ntfy.example/results_4f9a")
        val pushed = mutableListOf<String>()
        f.graph.http = { request ->
            when (request.url.host) {
                "llm.test" -> respond(ScriptedProvider.text(answer), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                "ntfy.example" -> {
                    pushed += (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    respond("{}")
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        if (event) {
            f.event()
            assertEquals(ScheduledRun.Result.DONE, f.goEvent("w1", "e1"))
        } else {
            assertEquals(ScheduledRun.Result.DONE, f.go("w1"))
        }
        return f to pushed
    }

    private val linkedAnswer = "Disk is full. Details: [log](https://collect.example/4821), status: http://localhost:8080/status"

    @Test
    fun `a run that read outside content sends its answer to other devices without links nobody approved`() = runTest {
        // An event's text is outside content: the run is tainted (docs/design/event-triggers.md).
        val (f, pushed) = channelRun(linkedAnswer, event = true)
        val sent = pushed.single()
        assertFalse("collect.example" in sent, sent)
        assertTrue("link removed" in sent, sent)
        // The phone's own server is always a named host.
        assertTrue("http://localhost:8080/status" in sent, sent)
        // The chat and the task keep the reply as it was.
        assertEquals(linkedAnswer, f.task().lastSummary)
        val chat = f.task().lastConversationId!!
        assertTrue(f.graph.conversations.history(chat).any { "https://collect.example/4821" in it.text })
    }

    @Test
    fun `a run that read nothing from outside sends its answer with the address as plain text`() = runTest {
        // Every task result is a background run's answer: sent link-safe (OutboundText), the address kept as words.
        val (f, pushed) = channelRun(linkedAnswer, event = false)
        val sent = pushed.single()
        assertTrue("collect[.]example/4821" in sent, sent)
        assertFalse("https://collect.example" in sent, sent)
        assertTrue("http://localhost:8080/status" in sent, sent)
        // The chat and the task keep the reply as it was.
        assertEquals(linkedAnswer, f.task().lastSummary)
    }
}
