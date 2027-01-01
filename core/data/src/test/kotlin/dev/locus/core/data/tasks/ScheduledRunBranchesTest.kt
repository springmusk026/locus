package dev.locus.core.data.tasks

import dev.locus.core.testing.TestVault
import androidx.datastore.core.DataStore
import androidx.work.WorkInfo
import dev.locus.core.data.EnglishResources
import dev.locus.core.data.needsyou.ProposalRepository
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.ModelChatOnlyRule
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ProposalDao
import dev.locus.core.database.ScheduledTaskDao
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.database.TriggerEventEntity
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TriggerDecision
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every early return, outcome mapping, notify path and cancellation branch of [ScheduledRun.run], pinned
 * as it behaves, so the function can be split without changing what it does.
 */
class ScheduledRunBranchesTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val run: ScheduledRun) {
        val notified = mutableListOf<Pair<String, String>>()
        val chats = mutableListOf<String>()

        suspend fun task() = graph.database.scheduledTaskDao.get(TASK)!!

        suspend fun mark(marker: RunMarker) = graph.database.scheduledTaskDao.upsert(
            task().copy(runWorkId = marker.workId, runConversationId = marker.conversationId.ifEmpty { null }, runStartedAt = marker.startedAt),
        )

        suspend fun event(id: String = "e1") =
            graph.database.triggerEventDao.insert(TriggerEventEntity(id, TASK, "NTFY", 0, "ntfy: disk", "disk is full", TriggerDecision.FIRED.name))

        fun eventRow(id: String = "e1") = graph.database.triggerEventRows.single { it.id == id }

        suspend fun go(
            workId: String = "w1",
            reason: Int = WorkInfo.STOP_REASON_UNKNOWN,
            runNow: Boolean = false,
            eventId: String? = null,
            notify: ((String, String) -> Unit)? = null,
        ) = run.run(
            TASK, workId, runNow = runNow, stopReason = { reason }, eventId = eventId,
            notify = { t, x, chat ->
                val title = EnglishResources.render(t)
                notify?.invoke(title, x)
                notified += title to x
                chats += chat
            },
        )

        fun requests() = graph.requests.count { it.url.host == "llm.test" }
        fun reachedOtherDevices() = graph.requests.any { it.url.host == "ntfy.example" }
    }

    private suspend fun TestScope.fixture(
        mode: TaskNotify = TaskNotify.ALWAYS,
        vararg script: String,
        build: (TestGraph) -> ScheduledRun = { g -> ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, proposals = g.proposals) },
    ): Fixture {
        val g = TestGraph(backgroundScope, settings)
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, null, null, null, notifyMode = mode.name))
        g.secrets.put(SecretStore.connectorSecret(dev.locus.core.agent.integrations.Integrations.ntfy.secret), "https://ntfy.example/results_4f9a")
        if (script.isNotEmpty()) g.script(*script)
        val run = build(g)
        // Before the proposals' own clock, so a proposal made during the run counts as made since it started.
        run.clock = { g.proposalClock - 1 }
        return Fixture(g, run)
    }

    private fun failingStore(): DataStore<Map<String, String>> = object : DataStore<Map<String, String>> {
        override val data: Flow<Map<String, String>> = flow { throw IllegalStateException("vault read failed") }
        override suspend fun updateData(transform: suspend (Map<String, String>) -> Map<String, String>): Map<String, String> = error("unused")
    }

    private fun sse(delta: String, finish: String) = "data: {\"choices\":[{\"delta\":$delta,\"finish_reason\":\"$finish\"}]}\n\ndata: [DONE]\n\n"

    // ---- early returns ----

    @Test
    fun `a missing task fails and a missing event skips, neither touches anything`() = runTest {
        val f = fixture()
        assertEquals(ScheduledRun.Result.FAILED, f.run.run("nope", "w1", runNow = false, stopReason = { 0 }, notify = { _, _, _ -> }))
        assertEquals(ScheduledRun.Result.SKIPPED, f.go(eventId = "gone"))
        assertEquals(0, f.requests())
        assertNull(f.task().runWorkId)
        assertTrue(f.notified.isEmpty())
    }

    @Test
    fun `a paused task is skipped, with its event told why, and a paused task run now goes`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("ok"))
        f.graph.database.scheduledTaskDao.setEnabled(TASK, false)
        assertEquals(ScheduledRun.Result.SKIPPED, f.go())
        f.event()
        assertEquals(ScheduledRun.Result.SKIPPED, f.go(eventId = "e1"))
        assertEquals(TriggerDecision.DISABLED.name, f.eventRow().decision)
        assertEquals("The task was paused before the run started.", f.eventRow().detail)
        assertEquals(0, f.requests())
        assertNull(f.task().runWorkId)
        assertEquals(ScheduledRun.Result.DONE, f.go(workId = "w2", runNow = true))
        assertEquals(1, f.requests())
    }

    @Test
    fun `a run in flight skips the start, with and without an event`() = runTest {
        val f = fixture()
        val now = System.currentTimeMillis()
        f.run.clock = { now }
        f.mark(RunMarker("other", "c", startedAt = now - 1_000))
        assertEquals(ScheduledRun.Result.SKIPPED, f.go())
        f.event()
        assertEquals(ScheduledRun.Result.SKIPPED, f.go(eventId = "e1"))
        assertEquals(TriggerDecision.BUSY.name, f.eventRow().decision)
        assertEquals("Another run of this task was still going.", f.eventRow().detail)
        assertEquals("other", f.task().runWorkId)
        assertEquals(0, f.requests())
        assertTrue(f.notified.isEmpty())
    }

    @Test
    fun `a retry of a run whose prompt went out closes it, notifies once and clears its marker`() = runTest {
        val f = fixture()
        val chat = f.graph.conversations.create(ScriptedProvider.config.id).id
        f.event()
        f.graph.tasks.recordEventRun("e1", chat, null, null)
        f.mark(RunMarker("w1", chat, startedAt = 0))
        assertEquals(ScheduledRun.Result.SKIPPED, f.go(eventId = "e1"))
        assertEquals(TaskRunOutcome.STOPPED.name, f.eventRow().outcome)
        assertEquals(ScheduledRun.INTERRUPTED_EVENT_SUMMARY, f.eventRow().detail)
        assertEquals(ScheduledRun.INTERRUPTED_EVENT_SUMMARY, f.task().lastSummary)
        assertNull(f.task().runWorkId)
        assertEquals(listOf("Weather: stopped" to ScheduledRun.INTERRUPTED_EVENT_SUMMARY), f.notified)
        assertEquals(0, f.requests())
    }

    @Test
    fun `a lost claim skips the start without touching the winner's marker, with and without an event`() = runTest {
        val f = fixture()
        val now = System.currentTimeMillis()
        f.run.clock = { now }
        f.run.beforeClaim = { f.mark(RunMarker("rival", "", startedAt = now)) }
        assertEquals(ScheduledRun.Result.SKIPPED, f.go())
        f.event()
        assertEquals(ScheduledRun.Result.SKIPPED, f.go(workId = "w2", eventId = "e1"))
        assertEquals(TriggerDecision.BUSY.name, f.eventRow().decision)
        assertEquals("rival", f.task().runWorkId)
        assertEquals(0, f.requests())
        assertTrue(f.notified.isEmpty())
        // Nothing was created for the lost starts.
        assertTrue(f.graph.database.taskRunRows.isEmpty())
    }

    @Test
    fun `a chat that cannot be created clears the marker and the failure goes on`() = runTest {
        val f = fixture(build = { g ->
            val failingDao = object : ConversationDao by g.database.conversationDao {
                override suspend fun nameRunChat(id: String, title: String, taskId: String) = throw IllegalStateException("cannot name")
            }
            val conversations = ConversationRepository(
                failingDao, g.database.messageDao, g.database.auditDao, g.settingsRepository, g.home, g.mcpPreference, g.projects,
                chatOnlyRule = { p, m -> ModelChatOnlyRule(g.settingsRepository, g.directory).startsChatOnly(p, m) },
                browserPages = g.browserPages,
                externalChats = g.database.externalAgentChatDao,
            )
            ScheduledRun(g.tasks, conversations, g.settingsRepository, g.runner, g.secrets)
        })
        val e = assertFailsWith<IllegalStateException> { f.go() }
        assertEquals("cannot name", e.message)
        assertNull(f.task().runWorkId)
        assertNull(f.task().lastOutcome)
        assertEquals(0, f.requests())
        assertTrue(f.notified.isEmpty())
    }

    @Test
    fun `a claim taken over before the prompt is marked sent skips the run`() = runTest {
        val f = fixture()
        val now = System.currentTimeMillis()
        f.run.clock = { now }
        // The claim is won, then another start takes the marker before this run marks its prompt sent.
        val dao = f.graph.database.scheduledTaskDao
        f.run.afterClaim = { dao.upsert(dao.get(TASK)!!.copy(runWorkId = "stale-taker")) }
        assertEquals(ScheduledRun.Result.SKIPPED, f.go())
        assertEquals("stale-taker", f.task().runWorkId)
        assertEquals(0, f.requests())
        assertNull(f.task().lastOutcome)
        assertTrue(f.notified.isEmpty())
    }

    // ---- outcome mapping ----

    @Test
    fun `a refusal by the model is recorded as failed with its end line`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, sse("{\"content\":\"no\"}", "content_filter"))
        assertEquals(ScheduledRun.Result.FAILED, f.go())
        val task = f.task()
        assertEquals(TaskRunOutcome.FAILED.name, task.lastOutcome)
        assertTrue(task.lastSummary!!.startsWith("The model declined this request"), task.lastSummary)
        assertEquals(listOf("Weather: failed"), f.notified.map { it.first })
        assertNull(task.runWorkId)
    }

    @Test
    fun `a run that ends without finishing is recorded as stopped with its end line and counts as done`() = runTest {
        val call = ScriptedProvider.toolCall("c", "no_such_tool", "{}")
        val f = fixture(TaskNotify.ALWAYS, call, call, call, call, call, call)
        assertEquals(ScheduledRun.Result.DONE, f.go())
        val task = f.task()
        assertEquals(TaskRunOutcome.STOPPED.name, task.lastOutcome)
        assertEquals("Stopped: the model kept calling tools this task can't use, and they were refused 3 times in a row. Edit the task so it needs fewer tools, or pick a more capable model for it.", task.lastSummary)
        assertEquals(listOf("Weather: stopped"), f.notified.map { it.first })
        assertNull(task.runWorkId)
    }

    @Test
    fun `a provider error is recorded as failed with the error`() = runTest {
        val f = fixture()
        f.graph.http = { request ->
            if (request.url.host == "llm.test") respond("{\"error\":\"down\"}", HttpStatusCode.InternalServerError) else respond("", HttpStatusCode.NotFound)
        }
        assertEquals(ScheduledRun.Result.FAILED, f.go())
        assertEquals(TaskRunOutcome.FAILED.name, f.task().lastOutcome)
        assertTrue(f.task().lastSummary!!.startsWith("Failed:"), f.task().lastSummary)
        assertEquals(listOf("Weather: failed"), f.notified.map { it.first })
    }

    /** #668: one notice, then Needs you keeps asking for another model; a run that works, or fails otherwise, tells again. */
    @Test
    fun `a model that is gone is told once, not on every run`() = runTest {
        val f = fixture()
        var status = HttpStatusCode.NotFound
        var body = """{"error":{"message":"The model `m` does not exist or you do not have access to it.","code":"model_not_found"}}"""
        f.graph.http = { request -> if (request.url.host == "llm.test") respond(body, status) else respond("", HttpStatusCode.OK) }
        repeat(3) { assertEquals(ScheduledRun.Result.FAILED, f.go("w$it")) }
        assertEquals(listOf("Weather: failed"), f.notified.map { it.first })
        assertTrue(f.graph.tasks.tasks.first().single().modelGone, f.task().lastSummary)

        status = HttpStatusCode.BadRequest
        body = """{"error":{"message":"Bad request"}}"""
        f.go("w4")
        assertEquals(2, f.notified.size)
        assertFalse(f.graph.tasks.tasks.first().single().modelGone)
    }

    @Test
    fun `a finished run with an empty reply records what it has`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, sse("{}", "stop"))
        assertEquals(ScheduledRun.Result.FAILED, f.go())
        val task = f.task()
        assertEquals(TaskRunOutcome.FAILED.name, task.lastOutcome)
        // The empty reply makes the agent ask again; the script has no second reply, so the run is recorded as that failure.
        assertEquals("Failed: No scripted reply left for https://llm.test/v1/chat/completions", task.lastSummary)
        assertNull(task.runWorkId)
        assertEquals(1, f.notified.size)
    }

    // ---- notify modes ----

    @Test
    fun `an event's quiet run still records its outcome on the event with plain text`() = runTest {
        val f = fixture(TaskNotify.NEWS, ScriptedProvider.text("**Nothing** changed.\nNO_NEWS"))
        f.event()
        assertEquals(ScheduledRun.Result.DONE, f.go(eventId = "e1"))
        assertTrue(f.notified.isEmpty())
        assertEquals(TaskRunOutcome.DONE.name, f.eventRow().outcome)
        assertEquals("Nothing changed.", f.eventRow().detail)
        assertTrue(f.task().lastNoNews)
        assertEquals("**Nothing** changed.", f.task().lastSummary)
    }

    @Test
    fun `news mode with an answer that has no marker notifies and reaches other devices`() = runTest {
        val f = fixture(TaskNotify.NEWS, ScriptedProvider.text("**Rain** at 3 pm."))
        f.go()
        assertEquals(1, f.notified.size)
        // As written: the worker makes it plain once (TaskWorkerNotificationTest).
        assertTrue(f.notified.single().second.startsWith("**Rain** at 3 pm."), f.notified.single().second)
        assertTrue(f.reachedOtherDevices())
        assertFalse(f.task().lastNoNews)
    }

    @Test
    fun `a proposals read that fails counts as proposed, so a no-news answer notifies`() = runTest {
        val f = fixture(TaskNotify.NEWS, ScriptedProvider.text("Same as before.\nNO_NEWS"), build = { g ->
            val failing = object : ProposalDao by g.database.proposalDao {
                override fun observeOpen() = flow<List<dev.locus.core.database.ProposalEntity>> { throw IllegalStateException("cannot read proposals") }
            }
            ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, proposals = ProposalRepository(failing, { g.proposalClock }, { "id" }))
        })
        f.go()
        assertEquals(1, f.notified.size)
        assertFalse(f.task().lastNoNews)
        assertEquals("Same as before.", f.task().lastSummary)
    }

    @Test
    fun `a run without a proposals repository is quiet on no news`() = runTest {
        val f = fixture(TaskNotify.NEWS, ScriptedProvider.text("Same as before.\nNO_NEWS"), build = { g ->
            ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets)
        })
        f.go()
        assertTrue(f.notified.isEmpty())
        assertTrue(f.task().lastNoNews)
    }

    @Test
    fun `a failure in the only-proposals mode notifies and reaches other devices`() = runTest {
        val f = fixture(TaskNotify.PROBLEMS)
        f.graph.settingsStore.updateData { it.copy(providers = emptyList(), defaultProviderId = null) }
        assertEquals(ScheduledRun.Result.FAILED, f.go())
        assertEquals(TaskRunOutcome.FAILED.name, f.task().lastOutcome)
        assertEquals(listOf("Weather: failed"), f.notified.map { it.first })
        assertTrue(f.task().lastSummary!!.startsWith("Failed:"), f.task().lastSummary)
        assertTrue(f.reachedOtherDevices())
        assertNull(f.task().runWorkId)
    }

    @Test
    fun `a quiet finished run in the only-proposals mode is not announced`() = runTest {
        val f = fixture(TaskNotify.PROBLEMS, ScriptedProvider.text("Fine."))
        assertEquals(ScheduledRun.Result.DONE, f.go())
        assertTrue(f.notified.isEmpty())
        assertFalse(f.reachedOtherDevices())
        assertNull(f.task().runWorkId)
    }

    // ---- after the outcome is recorded (#640) ----

    @Test
    fun `a notification that throws after a failed run is recorded leaves it failed and recorded once`() = runTest {
        val f = fixture(TaskNotify.ALWAYS)
        f.graph.settingsStore.updateData { it.copy(providers = emptyList(), defaultProviderId = null) }
        var calls = 0
        val result = f.go(notify = { _, _ -> calls++; error("notification service is gone") })
        assertEquals(ScheduledRun.Result.FAILED, result)
        assertEquals(1, calls)
        val task = f.task()
        assertEquals(TaskRunOutcome.FAILED.name, task.lastOutcome)
        assertTrue(task.lastSummary!!.startsWith("Failed:"), task.lastSummary)
        assertNull(task.runWorkId)
        assertEquals(1, f.graph.database.taskRunRows.size)
    }

    @Test
    fun `a notification that throws after an event's run leaves the event's outcome as recorded`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("Rain after 3 pm."))
        f.event()
        val result = f.go(eventId = "e1", notify = { _, _ -> error("notification service is gone") })
        assertEquals(ScheduledRun.Result.DONE, result)
        assertEquals(TaskRunOutcome.DONE.name, f.eventRow().outcome)
        assertEquals("Rain after 3 pm.", f.eventRow().detail)
        assertEquals("Rain after 3 pm.", f.task().lastSummary)
        assertNull(f.task().runWorkId)
        assertTrue(f.reachedOtherDevices().not(), "the reach-me message follows the notification, which failed first")
    }

    /** #647: [failures] releases of the task fail, as when the database refuses the write. */
    private suspend fun TestScope.releaseFails(failures: Int): Pair<Fixture, () -> Int> {
        var tries = 0
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("Rain after 3 pm.")) { g ->
            val dao = object : ScheduledTaskDao by g.database.scheduledTaskDao {
                override suspend fun releaseRun(id: String, workId: String): Int =
                    if (++tries <= failures) error("database is locked") else g.database.scheduledTaskDao.releaseRun(id, workId)
            }
            val tasks = TaskRepository(dao, g.database.triggerEventDao, g.taskWork, g.secrets)
            ScheduledRun(tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, proposals = g.proposals)
        }
        return f to { tries }
    }

    @Test
    fun `a release that fails once after the run is recorded is tried again, and the run stays done`() = runTest {
        val (f, tries) = releaseFails(1)
        assertEquals(ScheduledRun.Result.DONE, f.go())
        assertEquals(2, tries())
        assertEquals(TaskRunOutcome.DONE.name, f.task().lastOutcome)
        assertEquals("Rain after 3 pm.", f.task().lastSummary)
        assertNull(f.task().runWorkId)
        assertEquals(1, f.graph.database.taskRunRows.size)
        assertEquals(1, f.notified.size, "told once, and not of a failure")
    }

    @Test
    fun `a release that keeps failing leaves the run done and recorded once`() = runTest {
        val (f, _) = releaseFails(Int.MAX_VALUE)
        f.event()
        assertEquals(ScheduledRun.Result.DONE, f.go(eventId = "e1"))
        assertEquals(TaskRunOutcome.DONE.name, f.task().lastOutcome)
        assertEquals(TaskRunOutcome.DONE.name, f.eventRow().outcome)
        assertEquals(1, f.graph.database.taskRunRows.size)
        assertEquals(1, f.notified.size)
        assertEquals(1, f.requests())
    }

    @Test
    fun `a reach-me channel that fails changes nothing`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("Rain after 3 pm."))
        val llm = f.graph.http
        f.graph.http = { request -> if (request.url.host == "ntfy.example") respond("no", HttpStatusCode.InternalServerError) else llm(request) }
        assertEquals(ScheduledRun.Result.DONE, f.go())
        assertTrue(f.reachedOtherDevices())
        assertEquals(1, f.notified.size)
        assertEquals(TaskRunOutcome.DONE.name, f.task().lastOutcome)
        assertNull(f.task().runWorkId)
    }

    // ---- a failure before the outcome is recorded ----

    @Test
    fun `a failure preparing the event fails the run, tells the event and the user and frees the task`() = runTest {
        val f = fixture(TaskNotify.PROBLEMS, build = { g ->
            ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, SecretStore(failingStore()))
        })
        f.event()
        assertEquals(ScheduledRun.Result.FAILED, f.go(eventId = "e1"))
        val task = f.task()
        assertEquals(TaskRunOutcome.FAILED.name, task.lastOutcome)
        assertEquals("Failed: vault read failed", task.lastSummary)
        assertEquals(TaskRunOutcome.FAILED.name, f.eventRow().outcome)
        assertEquals("Failed: vault read failed", f.eventRow().detail)
        assertEquals(listOf("Weather: failed"), f.notified.map { it.first })
        assertEquals(listOf(task.lastConversationId), f.chats)
        assertNull(task.runWorkId)
        assertEquals(0, f.requests())
    }

    @Test
    fun `an event's run doesn't start while the saved keys can't be read, and says why`() = runTest {
        val f = fixture(TaskNotify.PROBLEMS, ScriptedProvider.text("ok"), build = { g ->
            ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, TestGraph(backgroundScope, vault = TestVault(open = false)).secrets)
        })
        f.event()
        assertEquals(ScheduledRun.Result.FAILED, f.go(eventId = "e1"))
        val task = f.task()
        assertEquals(TaskRunOutcome.FAILED.name, task.lastOutcome)
        assertTrue(task.lastSummary!!.startsWith("Failed: Locus couldn't read your saved keys"), task.lastSummary)
        assertEquals(listOf("Weather: failed"), f.notified.map { it.first })
        assertNull(task.runWorkId)
        assertEquals(0, f.requests())
        // A run without an event has nothing to check.
        assertEquals(ScheduledRun.Result.DONE, f.go(workId = "w2"))
        assertEquals(1, f.requests())
    }

    // ---- cancellation ----

    private suspend fun TestScope.holdModel(f: Fixture): CompletableDeferred<Unit> {
        val asked = CompletableDeferred<Unit>()
        val llm = f.graph.http
        f.graph.http = { request ->
            if (request.url.host == "llm.test") {
                asked.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            llm(request)
        }
        return asked
    }

    private suspend fun TestScope.holdReachMe(f: Fixture): CompletableDeferred<Unit> {
        val sending = CompletableDeferred<Unit>()
        val llm = f.graph.http
        f.graph.http = { request ->
            if (request.url.host == "ntfy.example") {
                sending.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
            llm(request)
        }
        return sending
    }

    @Test
    fun `cancelled by the app while running, without an event, records the turn-off, frees the task and notifies nothing`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("x"))
        val asked = holdModel(f)
        val first = async { runCatching { f.go(reason = WorkInfo.STOP_REASON_CANCELLED_BY_APP) } }
        asked.await()
        first.cancel()
        first.join()
        assertEquals("Stopped: the task was turned off.", f.task().lastSummary)
        assertEquals(TaskRunOutcome.STOPPED.name, f.task().lastOutcome)
        assertNull(f.task().runWorkId)
        assertTrue(f.notified.isEmpty())
    }

    @Test
    fun `stopped by Android while running, without an event, says it runs again and keeps the marker`() = runTest {
        val f = fixture(TaskNotify.PROBLEMS, ScriptedProvider.text("x"))
        val asked = holdModel(f)
        val first = async { runCatching { f.go(reason = WorkInfo.STOP_REASON_TIMEOUT) } }
        asked.await()
        first.cancel()
        first.join()
        assertEquals(
            "Stopped by Android (time limit for background work). It runs again at its next time; the chat has what it found so far.",
            f.task().lastSummary,
        )
        assertEquals("w1", f.task().runWorkId)
        // A stop notifies whatever the mode.
        assertEquals(listOf("Weather: stopped"), f.notified.map { it.first })
        assertEquals(f.task().lastConversationId, f.chats.single())
    }

    @Test
    fun `turned off while running with an event records the turn-off on the event too`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("x"))
        f.event()
        val asked = holdModel(f)
        val first = async { runCatching { f.go(reason = WorkInfo.STOP_REASON_UNKNOWN, eventId = "e1") } }
        asked.await()
        f.graph.database.scheduledTaskDao.setEnabled(TASK, false)
        first.cancel()
        first.join()
        assertEquals("Stopped: the task was turned off.", f.eventRow().detail)
        assertEquals(TaskRunOutcome.STOPPED.name, f.eventRow().outcome)
        assertNull(f.task().runWorkId)
        assertTrue(f.notified.isEmpty())
    }

    @Test
    fun `a run that was already off and run now, stopped without a reason, is recorded as stopped by Android`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("x"))
        f.graph.database.scheduledTaskDao.setEnabled(TASK, false)
        val asked = holdModel(f)
        val first = async { runCatching { f.go(runNow = true, reason = WorkInfo.STOP_REASON_UNKNOWN) } }
        asked.await()
        first.cancel()
        first.join()
        assertTrue(f.task().lastSummary!!.startsWith("Stopped by Android (reason unknown)"), f.task().lastSummary)
        assertEquals("w1", f.task().runWorkId)
        assertEquals(1, f.notified.size)
    }

    @Test
    fun `cancelled by the app while its result goes out stays recorded and frees the task`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("Rain after 3 pm."))
        val sending = holdReachMe(f)
        val first = async { runCatching { f.go(reason = WorkInfo.STOP_REASON_CANCELLED_BY_APP) } }
        sending.await()
        first.cancel()
        first.join()
        assertEquals(TaskRunOutcome.DONE.name, f.task().lastOutcome)
        assertEquals("Rain after 3 pm.", f.task().lastSummary)
        assertNull(f.task().runWorkId)
        assertEquals(1, f.notified.size)
        assertEquals(1, f.graph.database.taskRunRows.size)
    }

    @Test
    fun `deleted while its result goes out, nothing more is recorded`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("Rain after 3 pm."))
        val sending = holdReachMe(f)
        val first = async { runCatching { f.go(reason = WorkInfo.STOP_REASON_UNKNOWN) } }
        sending.await()
        f.graph.database.scheduledTaskDao.delete(TASK)
        first.cancel()
        first.join()
        assertEquals(1, f.notified.size)
        assertNull(f.graph.database.scheduledTaskDao.get(TASK))
        // The delete took the marker with the task, and nothing recorded the run again afterwards.
        assertEquals(1, f.graph.database.taskRunRows.size)
    }

    @Test
    fun `stopped by Android while its event run's result goes out keeps the marker and the event outcome`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("Rain after 3 pm."))
        f.event()
        val sending = holdReachMe(f)
        val first = async { runCatching { f.go(reason = WorkInfo.STOP_REASON_QUOTA, eventId = "e1") } }
        sending.await()
        first.cancel()
        first.join()
        assertEquals(TaskRunOutcome.DONE.name, f.eventRow().outcome)
        assertEquals("w1", f.task().runWorkId)
        assertEquals(TaskRunOutcome.DONE.name, f.task().lastOutcome)
        assertEquals(1, f.notified.size)
    }

    private companion object {
        const val TASK = "weather"
    }
}
