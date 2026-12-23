package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentStatus
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A background helper's report that nobody had collected when Locus died reaches its chat after the restart, exactly
 * once, whatever step the dying process had got to (#857): nothing asks the model by itself, the chat offers Continue,
 * and Continue works. A process "dies" by cancelling its graph's scope; the next one is a new graph over the same
 * files and database.
 */
class HelperReportsRestartTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("agent_spawn" to ToolPolicy.ALLOW, "agent_wait" to ToolPolicy.ALLOW, "agent_send" to ToolPolicy.ALLOW),
    )

    private val root: File = Files.createTempDirectory("locus-restart").toFile()

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun body(request: HttpRequestData) = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun MockRequestHandleScope.sse(text: String) = respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))

    private val spawn = ScriptedProvider.toolCall(
        "s1", "agent_spawn",
        buildJsonObject {
            put("type", "researcher")
            put("task", RIDDLE)
            put("background", true)
        }.toString(),
    )

    private fun TestGraph.chatRequests() = synchronized(requests) { requests.count { it.url.host == "llm.test" } }

    /**
     * The first process: the agent starts a background helper, which finishes at once; the agent's next request hangs,
     * or, with [collect], calls agent_wait once [collect] is completed (and the request after that hangs).
     */
    private fun TestGraph.helperFinishesMidTurn(collect: CompletableDeferred<Unit>? = null) {
        http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "\"tool_call_id\":\"w1\"" in sent -> awaitCancellation()
                    "\"tool_call_id\":\"s1\"" in sent -> {
                        collect?.await() ?: awaitCancellation()
                        sse(ScriptedProvider.toolCall("w1", "agent_wait", """{"ids":[]}"""))
                    }
                    RIDDLE in sent -> sse(ScriptedProvider.text("Finding: 42."))
                    else -> sse(spawn)
                }
            }
        }
    }

    /** Later processes: every request gets a plain answer, so Continue shows it works. */
    private fun TestGraph.answerAll() {
        http = { request -> if (request.url.host == "llm.test") sse(ScriptedProvider.text("Carrying on.")) else respond("", HttpStatusCode.NotFound) }
    }

    private fun TestScope.ownScope() = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))

    private class Died(val db: dev.locus.core.testing.FakeDatabase, val chat: String, val helper: String, val record: File, val first: TestGraph)

    /** Runs the first process until the helper's report waits uncollected (saved), then kills it. */
    private suspend fun TestScope.diedWithReportWaiting(collect: Boolean = false): Died {
        val scope = ownScope()
        val g = TestGraph(scope, settings, root = root)
        val collectNow = CompletableDeferred<Unit>()
        g.helperFinishesMidTurn(collectNow.takeIf { collect })
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.runner
        runCurrent()
        g.runner.send(chat, "solve the riddle")
        runCurrent()
        val helper = g.conversations.helpers(chat).single().id
        val record = File(g.context.noBackupFilesDir, "helper-reports/$helper.json")
        assertTrue(record.isFile, "saved as the helper finished")
        if (collect) {
            collectNow.complete(Unit)
            runCurrent()
        }
        assertTrue(g.runner.states.value.getValue(chat).running)
        scope.cancel()
        runCurrent()
        return Died(g.database, chat, helper, record, g)
    }

    /** A new process over the same storage; [scope] null: the test's own. */
    private fun TestScope.startAgain(died: Died, scope: CoroutineScope? = null, with: AppSettings = settings): TestGraph =
        TestGraph(scope ?: backgroundScope, with, root = root, database = died.db).also { it.answerAll() }

    /** How many messages of [chat] hold the helper's report: a note or a tool result. */
    private suspend fun TestGraph.reportsIn(chat: String) = conversations.history(chat).count { m ->
        m.parts.any { p -> (p is Part.Text && "Finding: 42." in p.text) || (p is Part.ToolResult && "Finding: 42." in p.content) }
    }

    private fun savedRecord(died: Died): SavedHelperReport =
        HelperReportFiles(died.record.parentFile).load().single { it.agentId == died.helper }

    /**
     * After [died]: the report is in the chat once, nothing was asked, the chat offers Continue, the record is gone. Then a
     * second restart changes nothing, and Continue goes on.
     */
    private suspend fun TestScope.assertDeliveredOnce(died: Died) {
        val scope = ownScope()
        val second = startAgain(died, scope)
        second.runner
        runCurrent()
        assertEquals(1, second.reportsIn(died.chat), second.conversations.history(died.chat).joinToString { it.role.name })
        assertEquals(0, second.chatRequests(), "nothing asked the model by itself")
        assertTrue(second.runner.states.value.getValue(died.chat).interrupted, "the chat offers Continue")
        assertFalse(died.record.exists())
        assertFalse(second.runner.states.value.getValue(died.chat).running)
        scope.cancel()
        runCurrent()

        val third = startAgain(died)
        third.runner
        runCurrent()
        assertEquals(1, third.reportsIn(died.chat))
        assertEquals(0, third.chatRequests())
        third.runner.resume(died.chat)
        third.runner.states.first { it[died.chat]?.running == false && third.chatRequests() == 1 }
        runCurrent()
        assertEquals("Carrying on.", third.conversations.history(died.chat).last().text)
        assertEquals(1, third.reportsIn(died.chat))
    }

    @Test
    fun `saved but its status not set yet`() = runTest {
        val died = diedWithReportWaiting()
        // Killed between saving the report and saving the helper's status.
        died.first.conversations.setHelperStatus(died.helper, SubagentStatus.RUNNING)
        assertDeliveredOnce(died)
        assertEquals(SubagentStatus.COMPLETED, startAgain(died).conversations.get(died.helper)?.agentStatus, "not interrupted: it had finished")
    }

    @Test
    fun `its status set, not delivered`() = runTest {
        val died = diedWithReportWaiting()
        assertEquals(SubagentStatus.COMPLETED, died.first.conversations.get(died.helper)?.agentStatus)
        assertDeliveredOnce(died)
    }

    @Test
    fun `its note named but not stored`() = runTest {
        val died = diedWithReportWaiting()
        HelperReportFiles(died.record.parentFile).write(savedRecord(died).copy(messageId = "never-stored"))
        assertDeliveredOnce(died)
    }

    @Test
    fun `its note stored but the record not removed`() = runTest {
        val died = diedWithReportWaiting()
        val record = savedRecord(died)
        HelperReportFiles(died.record.parentFile).write(record.copy(messageId = "note-1"))
        died.first.conversations.append(
            Message("note-1", died.chat, Role.USER, listOf(Part.Text("[sub-agent report] Researcher #1 finished"), Part.Text(ModeNote.result(record.report))), record.finishedAt + 1),
        )
        assertDeliveredOnce(died)
    }

    @Test
    fun `collected by agent_wait but the step not stored`() = runTest {
        val died = diedWithReportWaiting()
        died.first.conversations.append(
            Message("a2", died.chat, Role.ASSISTANT, listOf(Part.ToolCall("w1", "agent_wait", """{"ids":["${died.helper}"]}""")), savedRecord(died).finishedAt + 1),
        )
        assertDeliveredOnce(died)
        // The cut-off call was answered first, the report came after it.
        val history = startAgain(died).conversations.history(died.chat)
        val answered = history.indexOfFirst { m -> m.toolResults.any { it.callId == "w1" } }
        val note = history.indexOfFirst { m -> m.role == Role.USER && "Finding: 42." in m.parts.filterIsInstance<Part.Text>().joinToString { it.text } }
        assertTrue(answered in 0 until note, history.joinToString { it.role.name })
    }

    @Test
    fun `collected and stored, the record not removed yet`() = runTest {
        val died = diedWithReportWaiting()
        val record = savedRecord(died)
        val repo = died.first.conversations
        repo.append(Message("a2", died.chat, Role.ASSISTANT, listOf(Part.ToolCall("w1", "agent_wait", "{}")), record.finishedAt + 1))
        repo.append(Message("t2", died.chat, Role.TOOL, listOf(Part.ToolResult("w1", "agent_wait", record.report)), record.finishedAt + 2))
        assertDeliveredOnce(died)
    }

    @Test
    fun `collected by agent_wait and stored, the record goes at once`() = runTest {
        val died = diedWithReportWaiting(collect = true)
        assertFalse(died.record.exists(), "the stored tool result holds it")
        assertEquals(1, died.first.reportsIn(died.chat))
        assertDeliveredOnce(died)
    }

    @Test
    fun `Stop with a report waiting, then the process dies while the report is being stored`() = runTest {
        val scope = ownScope()
        val g = TestGraph(scope, settings, root = root)
        g.helperFinishesMidTurn()
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val other = g.conversations.create(ScriptedProvider.config.id).id
        g.runner
        runCurrent()
        g.runner.send(chat, "solve the riddle")
        runCurrent()
        val helper = g.conversations.helpers(chat).single().id
        // The store is busy (an empty chat being adopted), so the report's note waits to be written.
        val unlock = CompletableDeferred<Unit>()
        backgroundScope.launch { g.conversations.adoptForAgent(other) { unlock.await(); null } }
        runCurrent()
        g.runner.cancel(chat)
        runCurrent()
        assertEquals(0, g.reportsIn(chat))
        scope.cancel()
        runCurrent()

        val died = Died(g.database, chat, helper, File(g.context.noBackupFilesDir, "helper-reports/$helper.json"), g)
        assertTrue(died.record.isFile)
        assertDeliveredOnce(died)
    }

    /**
     * The agent starts a background helper, then asks to write a note: the card parks, the helper finishes after that
     * (its report saved, nobody to take it), and the process dies. Answering the card later: the model's write result is
     * "Saved.", or, with [continueHelper], it continues the helper in the background with agent_send. With [collectFirst]
     * the same step collects the report with agent_wait (call w1) before the write that parks.
     */
    private fun TestGraph.parkedScript(release: CompletableDeferred<Unit>, continueHelper: Boolean = false, collectFirst: Boolean = false) {
        http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "[sub-agent report]" in sent -> sse(ScriptedProvider.text(if ("Finding: 43." in sent) "The answer is 43." else "The answer is 42."))
                    FOLLOW_UP in sent -> sse(ScriptedProvider.text("Finding: 43."))
                    "\"tool_call_id\":\"c2\"" in sent -> sse(ScriptedProvider.text("Sent."))
                    "\"tool_call_id\":\"k1\"" in sent && continueHelper -> sse(sendTo(helperIn(sent), background = true))
                    "\"tool_call_id\":\"k1\"" in sent -> sse(ScriptedProvider.text("Saved."))
                    "\"tool_call_id\":\"s1\"" in sent && collectFirst -> sse(COLLECT_THEN_WRITE)
                    "\"tool_call_id\":\"s1\"" in sent -> sse(ScriptedProvider.toolCall("k1", "write_file", """{"path":"notes.md","content":"hello"}"""))
                    RIDDLE in sent -> {
                        release.await()
                        sse(ScriptedProvider.text("Finding: 42."))
                    }
                    else -> sse(spawn)
                }
            }
        }
    }

    /** The helper agent_spawn started, as its result names it. */
    private fun helperIn(sent: String) = Regex("agent-[0-9a-f]{8}").find(sent)!!.value

    /** agent_send (call c2) continuing [helper]. */
    private fun sendTo(helper: String, background: Boolean) = ScriptedProvider.toolCall(
        "c2", "agent_send",
        buildJsonObject {
            put("agent_id", helper)
            put("message", "Look again at the second crossing and say whether the answer changes.")
            put("background", background)
        }.toString(),
    )

    private suspend fun TestScope.diedParked(continueHelper: Boolean = false, collectFirst: Boolean = false): Died {
        val scope = ownScope()
        val g = TestGraph(scope, settings, root = root)
        val release = CompletableDeferred<Unit>()
        g.parkedScript(release, continueHelper, collectFirst)
        if (collectFirst) release.complete(Unit)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.runner
        runCurrent()
        g.runner.send(chat, "solve the riddle and save a note")
        g.runner.states.first { it[chat]?.parked != null && it[chat]?.running == false }
        release.complete(Unit)
        runCurrent()
        val helper = g.conversations.helpers(chat).single().id
        val died = Died(g.database, chat, helper, File(g.context.noBackupFilesDir, "helper-reports/$helper.json"), g)
        assertTrue(died.record.isFile)
        scope.cancel()
        runCurrent()
        return died
    }

    private fun TestScope.startParkedAgain(died: Died, continueHelper: Boolean = false): TestGraph =
        TestGraph(backgroundScope, settings, root = root, database = died.db).also { it.parkedScript(CompletableDeferred(Unit), continueHelper) }

    /** How often [text] is in [chat]'s messages, all parts. */
    private suspend fun TestGraph.occurrences(chat: String, text: String) = conversations.history(chat).sumOf { m ->
        m.parts.sumOf { p ->
            val t = when (p) {
                is Part.Text -> p.text
                is Part.ToolResult -> p.content
                else -> ""
            }
            t.split(text).size - 1
        }
    }

    @Test
    fun `a parked chat gets the report once its card is answered, never after its unanswered call`() = runTest {
        val died = diedParked()
        val chat = died.chat
        val again = startParkedAgain(died)
        val runner = again.runner
        runner.states.first { it[chat]?.parked != null }
        runCurrent()
        assertEquals(0, again.reportsIn(chat), "nothing after the unanswered call")
        assertEquals(Role.ASSISTANT, again.conversations.history(chat).last().role)
        assertEquals(0, again.chatRequests())
        assertTrue(died.record.isFile)

        runner.answer("k1", true)
        runner.states.first { it[chat]?.running == false && it[chat]?.parked == null && again.chatRequests() == 2 }
        runCurrent()
        val history = again.conversations.history(chat)
        assertEquals(1, again.reportsIn(chat))
        assertEquals("hello", File(again.workspace.base, "notes.md").readText())
        assertEquals(1, history.count { m -> m.toolResults.any { it.callId == "k1" } })
        assertEquals("The answer is 42.", history.last().text)
        assertFalse(died.record.exists())
    }

    @Test
    fun `a parked chat whose helper is continued after the answer gets the new report once`() = runTest {
        val died = diedParked(continueHelper = true)
        val chat = died.chat
        val again = startParkedAgain(died, continueHelper = true)
        val runner = again.runner
        runner.states.first { it[chat]?.parked != null }
        runCurrent()

        runner.answer("k1", true)
        runner.states.first { it[chat]?.running == false && it[chat]?.parked == null && again.chatRequests() == 4 }
        runCurrent()
        assertEquals(1, again.occurrences(chat, "Finding: 43."), again.conversations.history(chat).joinToString { it.role.name })
        assertEquals(0, again.reportsIn(chat), "the earlier report isn't its answer any more")
        assertEquals("The answer is 43.", again.conversations.history(chat).last().text)
        assertFalse(died.record.exists())
    }

    /** A second chat cut off mid-call, whose transcript read holds startup recovery until [reading] is completed. */
    private suspend fun holdRecovery(died: Died, reading: CompletableDeferred<Unit>) {
        val repo = died.first.conversations
        val other = repo.create(ScriptedProvider.config.id).id
        repo.appendUserMessage(other, "list the files")
        repo.append(Message("o1", other, Role.ASSISTANT, listOf(Part.ToolCall("x1", "list_files", "{}")), 1))
        died.db.beforeTreeRead = { id -> if (id == other) reading.await() }
    }

    /** After [holdRecovery] let go: the report is in once, after the card's [closing] result, and nothing was asked. */
    private suspend fun TestScope.assertKeptAfter(again: TestGraph, died: Died, closing: String) {
        runCurrent()
        val history = again.conversations.history(died.chat)
        val closed = history.indexOfFirst { m -> m.toolResults.any { it.callId == "k1" && it.content == closing } }
        val note = history.indexOfFirst { m -> m.role == Role.USER && "[sub-agent report]" in m.text }
        assertTrue(closed in 0 until note, history.joinToString { it.role.name })
        assertEquals(1, again.reportsIn(died.chat))
        assertEquals(0, again.chatRequests(), "nothing asked the model by itself")
        assertTrue(again.runner.states.value.getValue(died.chat).interrupted)
        assertFalse(died.record.exists())
    }

    @Test
    fun `a restored card that expires at once still gets the report kept after it`() = runTest {
        val died = diedParked()
        val reading = CompletableDeferred<Unit>()
        holdRecovery(died, reading)
        val again = startParkedAgain(died)
        // Locus starts more than 7 days later: the card expires as soon as it's back.
        again.runner.wallClock = { System.currentTimeMillis() + 8L * 24 * 60 * 60 * 1000 }
        runCurrent()
        assertEquals(true, again.runner.states.value.getValue(died.chat).parked?.expired)
        assertEquals(0, again.reportsIn(died.chat))

        reading.complete(Unit)
        assertKeptAfter(again, died, dev.locus.core.agent.ParkedApprovals.EXPIRED)
    }

    @Test
    fun `a restored card dismissed while Locus starts still gets the report kept after it`() = runTest {
        val died = diedParked()
        val reading = CompletableDeferred<Unit>()
        holdRecovery(died, reading)
        val again = startParkedAgain(died)
        val runner = again.runner
        runCurrent()
        assertEquals("k1", runner.states.value.getValue(died.chat).parked?.callId)
        runner.dismissParked(died.chat)
        runner.states.first { it[died.chat]?.parked == null }
        runCurrent()
        assertEquals(0, again.reportsIn(died.chat))

        reading.complete(Unit)
        assertKeptAfter(again, died, dev.locus.core.agent.ParkedApprovals.DISMISSED)
    }

    @Test
    fun `a restored card dismissed once Locus has started gets the report kept after it, without asking the model`() = runTest {
        val died = diedParked()
        val again = startParkedAgain(died)
        val runner = again.runner
        runner.states.first { it[died.chat]?.parked != null }
        runCurrent()
        assertEquals(0, again.reportsIn(died.chat), "it waits behind the card")
        runner.dismissParked(died.chat)
        runner.states.first { it[died.chat]?.parked == null }
        assertKeptAfter(again, died, dev.locus.core.agent.ParkedApprovals.DISMISSED)
    }

    /** The step's own agent_wait result holds the report: no note adds it again. */
    private suspend fun TestScope.assertOnlyInItsResult(again: TestGraph, died: Died) {
        runCurrent()
        val history = again.conversations.history(died.chat)
        assertTrue(history.any { m -> m.toolResults.any { it.callId == "w1" && "Finding: 42." in it.content } }, history.joinToString { it.role.name })
        assertEquals(1, again.reportsIn(died.chat))
        assertTrue(history.none { "[sub-agent report]" in it.text })
        assertEquals(0, again.chatRequests())
        assertFalse(died.record.exists())
    }

    @Test
    fun `a report its parked step had collected isn't added again when the card is dismissed`() = runTest {
        val died = diedParked(collectFirst = true)
        val again = startParkedAgain(died)
        val runner = again.runner
        runner.states.first { it[died.chat]?.parked != null }
        runCurrent()
        assertEquals(0, again.reportsIn(died.chat))
        runner.dismissParked(died.chat)
        runner.states.first { it[died.chat]?.parked == null }
        assertOnlyInItsResult(again, died)
    }

    @Test
    fun `a report its parked step had collected isn't added again when the card expires`() = runTest {
        val died = diedParked(collectFirst = true)
        val reading = CompletableDeferred<Unit>()
        holdRecovery(died, reading)
        val again = startParkedAgain(died)
        again.runner.wallClock = { System.currentTimeMillis() + 8L * 24 * 60 * 60 * 1000 }
        runCurrent()
        assertEquals(true, again.runner.states.value.getValue(died.chat).parked?.expired)
        reading.complete(Unit)
        assertOnlyInItsResult(again, died)
    }

    @Test
    fun `a message sent while the report is being added goes right after it`() = runTest {
        val died = diedWithReportWaiting()
        val storing = CompletableDeferred<Unit>()
        val stored = CompletableDeferred<Unit>()
        died.db.beforeLeafInsert = { row ->
            if (row.conversationId == died.chat && "[sub-agent report]" in row.partsJson && !stored.isCompleted) {
                storing.complete(Unit)
                stored.await()
            }
        }
        val again = startAgain(died)
        val runner = again.runner
        runCurrent()
        assertTrue(storing.isCompleted, "the note is being stored")
        runner.send(died.chat, "and what now?")
        runCurrent()
        assertEquals(0, again.chatRequests())

        stored.complete(Unit)
        runCurrent()
        runner.states.first { it[died.chat]?.running == false && again.chatRequests() == 1 }
        runCurrent()
        val history = again.conversations.history(died.chat)
        val note = history.indexOfFirst { "[sub-agent report]" in it.text }
        val sent = history.indexOfFirst { it.role == Role.USER && it.userText == "and what now?" }
        assertTrue(note in 0 until sent, history.joinToString { it.role.name })
        assertEquals("Carrying on.", history.last().text)
        assertTrue(runner.states.value.getValue(died.chat).queued.isEmpty())
    }

    @Test
    fun `a helper continued with agent_send drops its earlier report, so a restart doesn't pose it as the answer`() = runTest {
        val scope = ownScope()
        val g = TestGraph(scope, settings, root = root)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    // The continued helper is still working when the process dies.
                    FOLLOW_UP in sent -> awaitCancellation()
                    "\"tool_call_id\":\"s1\"" in sent -> {
                        val helper = helperIn(sent)
                        // Until its report is there to collect; no delay, which runCurrent wouldn't pass.
                        while (!g.subagents.engine.hasUncollected(chat)) kotlinx.coroutines.yield()
                        sse(sendTo(helper, background = false))
                    }
                    RIDDLE in sent -> sse(ScriptedProvider.text("Finding: 42."))
                    else -> sse(spawn)
                }
            }
        }
        // Dropped before the follow-up is stored: a death in between never poses the old report as its answer.
        var savedAtFollowUp: Boolean? = null
        g.database.beforeLeafInsert = { row ->
            if (FOLLOW_UP in row.partsJson && row.conversationId != chat) {
                savedAtFollowUp = File(g.context.noBackupFilesDir, "helper-reports/${row.conversationId}.json").exists()
            }
        }
        g.runner
        runCurrent()
        g.runner.send(chat, "solve the riddle")
        runCurrent()
        val helper = g.conversations.helpers(chat).single().id
        val record = File(g.context.noBackupFilesDir, "helper-reports/$helper.json")
        assertEquals(SubagentStatus.RUNNING, g.conversations.get(helper)?.agentStatus, "continued")
        assertEquals(false, savedAtFollowUp)
        assertFalse(record.exists(), "its earlier report is no longer the one to deliver")
        scope.cancel()
        runCurrent()
        // Cancelling its scope lets the helper save that it was cancelled; a killed process leaves it running.
        g.conversations.setHelperStatus(helper, SubagentStatus.RUNNING)

        val again = startAgain(Died(g.database, chat, helper, record, g))
        again.runner
        runCurrent()
        assertEquals(SubagentStatus.INTERRUPTED, again.conversations.get(helper)?.agentStatus)
        assertEquals(0, again.reportsIn(chat))
        assertTrue(again.conversations.history(chat).none { "[sub-agent report]" in it.text })
        assertEquals(0, again.chatRequests())
    }

    @Test
    fun `a note stored before its id was saved isn't added again`() = runTest {
        val died = diedWithReportWaiting()
        val record = savedRecord(died)
        // Delivered while the record couldn't be rewritten (a full disk): it names no message.
        died.first.conversations.append(
            Message("note-9", died.chat, Role.USER, listOf(Part.Text("[sub-agent report] Researcher #1 finished"), Part.Text(ModeNote.result(record.report))), record.finishedAt + 1),
        )
        assertDeliveredOnce(died)
    }

    @Test
    fun `collected by agent_wait whose stored result lost the report in the middle isn't added again`() = runTest {
        val died = diedWithReportWaiting()
        val record = savedRecord(died)
        HelperReportFiles(died.record.parentFile).write(record.copy(collectedBy = "w1"))
        val repo = died.first.conversations
        repo.append(Message("a2", died.chat, Role.ASSISTANT, listOf(Part.ToolCall("w1", "agent_wait", "{}")), record.finishedAt + 1))
        val cut = "<subagent_report agent=\"Researcher #2\" id=\"agent-00000000\" status=\"completed\">\nOther finding.\n…[cut: the middle is in .locus/out/agent_wait.txt]…"
        repo.append(Message("t2", died.chat, Role.TOOL, listOf(Part.ToolResult("w1", "agent_wait", cut)), record.finishedAt + 2))

        repeat(2) {
            val scope = ownScope()
            val again = startAgain(died, scope)
            again.runner
            runCurrent()
            assertTrue(again.conversations.history(died.chat).none { "[sub-agent report]" in it.text })
            assertEquals(0, again.chatRequests())
            assertFalse(died.record.exists())
            scope.cancel()
            runCurrent()
        }
    }

    @Test
    fun `collected by an agent_wait cut off with the process, it's added after recovery's answer`() = runTest {
        val died = diedWithReportWaiting()
        val record = savedRecord(died)
        HelperReportFiles(died.record.parentFile).write(record.copy(collectedBy = "w1"))
        died.first.conversations.append(Message("a2", died.chat, Role.ASSISTANT, listOf(Part.ToolCall("w1", "agent_wait", "{}")), record.finishedAt + 1))
        assertDeliveredOnce(died)
    }

    @Test
    fun `with reports set not to continue, the record stays and nothing is added`() = runTest {
        val died = diedWithReportWaiting()
        val again = startAgain(died, with = settings.copy(subagentReportsContinue = false))
        again.runner
        runCurrent()
        assertEquals(0, again.reportsIn(died.chat))
        assertEquals(0, again.chatRequests())
        assertTrue(died.record.isFile)
    }

    @Test
    fun `with reports set not to continue, a record older than a week goes`() = runTest {
        val died = diedWithReportWaiting()
        val again = startAgain(died, with = settings.copy(subagentReportsContinue = false))
        again.runner.wallClock = { System.currentTimeMillis() + 8L * 24 * 60 * 60 * 1000 }
        runCurrent()
        assertEquals(0, again.reportsIn(died.chat))
        assertFalse(died.record.exists(), "it doesn't pile up, nor arrive the day the setting is turned on")
    }

    @Test
    fun `one unreadable record doesn't keep the others from their chat`() = runTest {
        val died = diedWithReportWaiting()
        val dir = died.record.parentFile
        File(dir, "agent-badbadba.json").writeText("{\"agentId\":\"agent-bad")
        HelperReportFiles(dir).write(savedRecord(died).copy(agentId = "agent-gone0000", chatId = "a-deleted-chat"))
        assertDeliveredOnce(died)
        assertTrue(File(dir, "agent-badbadba.json.corrupt").isFile, "set aside, never deleted")
        assertFalse(File(dir, "agent-gone0000.json").exists(), "its chat is gone")
    }

    @Test
    fun `an edit waiting for recovery gets the report on the branch it goes on with`() = runTest {
        val died = diedWithReportWaiting()
        val first = died.first.conversations.history(died.chat).first { it.role == Role.USER }.id
        val again = startAgain(died)
        val gate = CompletableDeferred<Unit>()
        val runner = again.runner
        runner.beforeRecovery = { gate.await() }
        assertTrue(runner.edit(died.chat, first, "solve the riddle, briefly"))
        runCurrent()
        gate.complete(Unit)
        runner.states.first { it[died.chat]?.running == false && again.chatRequests() == 2 }
        runCurrent()

        val shown = again.conversations.history(died.chat)
        assertEquals("solve the riddle, briefly", shown.first().userText)
        assertEquals(1, again.reportsIn(died.chat), shown.joinToString { it.role.name })
        assertEquals("Carrying on.", shown.last().text)
        assertFalse(died.record.exists())
    }

    @Test
    fun `a branch switch waiting for recovery gets the report on the branch it shows, without running`() = runTest {
        val died = diedWithReportWaiting()
        val repo = died.first.conversations
        val history = repo.history(died.chat)
        val spawned = history.first { it.role == Role.ASSISTANT }.id
        // The chat shows another branch when the process dies.
        repo.appendUserMessage(died.chat, "something else", replacing = history.first { it.role == Role.USER }.id)
        val again = startAgain(died)
        val gate = CompletableDeferred<Unit>()
        val runner = again.runner
        runner.beforeRecovery = { gate.await() }
        runner.switchBranch(died.chat, spawned)
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        val shown = again.conversations.history(died.chat)
        assertTrue(shown.any { it.id == spawned }, "the branch switched to")
        assertEquals(1, again.reportsIn(died.chat), shown.joinToString { it.role.name })
        assertEquals(0, again.chatRequests())
        assertTrue(runner.states.value.getValue(died.chat).interrupted)
        assertFalse(died.record.exists())
    }

    private companion object {
        /** One step with two calls: agent_wait (w1), then the write that parks (k1). */
        val COLLECT_THEN_WRITE: String = run {
            fun call(index: Int, id: String, tool: String, arguments: String) = buildJsonObject {
                put("index", index)
                put("id", id)
                put("function", buildJsonObject { put("name", tool); put("arguments", arguments) })
            }
            val calls = listOf(call(0, "w1", "agent_wait", """{"ids":[]}"""), call(1, "k1", "write_file", """{"path":"notes.md","content":"hello"}"""))
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[${calls.joinToString(",")}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
        }

        /** How a helper's follow-up (agent_send) starts its note ([dev.locus.core.agent.tools.SubagentPrompts.followUp]). */
        const val FOLLOW_UP = "A follow-up from the main agent"

        const val RIDDLE = "Find the answer to the riddle of the river crossing. Report it in one line, with the reasoning that led to it, and nothing else."
    }
}
