package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Role
import dev.locus.core.model.TaskOutcome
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A parked approval wins over what the user did while Locus was starting, before the card was back (#857): the card
 * is restored and answerable, nothing runs on its unanswered call and nothing asks the model, and what was typed waits
 * in the queue, in order, to go once the card is answered or dismissed. Actions with nothing typed don't happen, as in
 * a busy chat. The parked run is made by a first runner, which then dies; a second one starts over the same storage
 * with its recovery held.
 */
class ParkedRestoreOrderTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private val write = ScriptedProvider.toolCall("k1", "write_file", """{"path":"notes.md","content":"hello"}""")

    private fun body(request: HttpRequestData) = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun MockRequestHandleScope.sse(text: String) = respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))

    /** The parked call's result gets "Saved."; a request with a queued message gets "Got it."; the first, the write call. */
    private fun TestGraph.answer() {
        http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "zebra" in sent -> sse(ScriptedProvider.text("Got it."))
                    "\"tool_call_id\":\"k1\"" in sent -> sse(ScriptedProvider.text("Saved."))
                    else -> sse(write)
                }
            }
        }
    }

    private fun TestGraph.chatRequests() = synchronized(requests) { requests.count { it.url.host == "llm.test" } }

    private fun TestGraph.written(): File = File(workspace.base, "notes.md")

    private fun TestGraph.restart(scope: CoroutineScope) = AgentRunner(
        context, scope, access, conversations, settingsRepository, tools, library, onDevice, helper, reviewer, subagents,
        sentRequests, questions, usage, directory, receipts, projects, deferred, changes, proposals,
    )

    private class Started(val chats: List<String>, val runner: AgentRunner, val gate: CompletableDeferred<Unit>) {
        val chat: String get() = chats.first()
    }

    /** [count] chats whose runs parked in a process that then died, and a new runner whose recovery waits for [Started.gate]. */
    private suspend fun TestScope.parkedThenStarting(g: TestGraph, count: Int = 1, note: String? = null): Started {
        g.answer()
        // One process per chat, each gone once its chat parked. Each restores the earlier ones' cards: virtual time moves in
        // small steps (as TestGraph's runner does it), so their holds don't expire while a run waits on a real thread.
        val chats = List(count) {
            val first = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
            first.launch { while (true) delay(66) }
            val old = g.restart(first)
            runCurrent()
            val chat = g.conversations.create(ScriptedProvider.config.id).id
            old.send(chat, "save a note", note = note)
            old.states.first { all -> all[chat]?.parked != null && all[chat]?.running == false }
            runCurrent()
            first.cancel()
            runCurrent()
            chat
        }
        val gate = CompletableDeferred<Unit>()
        val runner = g.restart(backgroundScope)
        runner.beforeRecovery = { gate.await() }
        return Started(chats, runner, gate)
    }

    private fun graph(scope: TestScope) = TestGraph(scope.backgroundScope, settings, dispatcher = StandardTestDispatcher(scope.testScheduler))

    /** The card is back and answerable, nothing ran or asked, the transcript ends on the call, the queue holds [queued]. */
    private suspend fun TestGraph.assertParkedWith(s: Started, queued: List<String>, chat: String = s.chat) {
        val state = s.runner.states.value.getValue(chat)
        assertEquals("k1", state.parked?.callId)
        assertEquals(listOf("k1"), s.runner.pendingApprovals.filter { it.conversationId == chat }.map { it.callId }, "chat ${s.chats.indexOf(chat)}: $state")
        assertFalse(state.running)
        assertEquals("", state.progress)
        assertEquals(0, s.runner.activeCount)
        assertFalse(written().exists())
        assertEquals(s.chats.size, chatRequests(), "only the first process's requests")
        assertEquals(Role.ASSISTANT, conversations.history(chat).last().role)
        assertEquals(queued, state.queued.map { it.text })
        assertTrue(File(context.noBackupFilesDir, "parked/$chat.json").isFile)
    }

    private suspend fun idle(runner: AgentRunner, chat: String) =
        runner.states.first { it[chat]?.running == false && it[chat]?.parked == null && it[chat]?.queued.isNullOrEmpty() }

    private suspend fun TestGraph.userTexts(chat: String) = conversations.history(chat).filter { it.role == Role.USER }.map { it.userText }

    @Test
    fun `a message sent before the card is back waits for it, and Allow runs the call once, then the message goes`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g)
        s.runner.send(s.chat, "zebra: add a title")
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()
        g.assertParkedWith(s, listOf("zebra: add a title"))

        s.runner.answer("k1", true)
        idle(s.runner, s.chat)
        runCurrent()

        assertEquals("hello", g.written().readText())
        val history = g.conversations.history(s.chat)
        assertEquals(1, history.count { m -> m.toolResults.any { it.callId == "k1" } })
        // The call's result first; the message joins at the resumed run's step boundary, and the model answers it.
        val result = history.indexOfFirst { m -> m.toolResults.any { it.callId == "k1" } }
        val message = history.indexOfFirst { it.role == Role.USER && it.userText == "zebra: add a title" }
        assertTrue(result in 0 until message, history.joinToString { it.role.name })
        assertEquals(listOf("save a note", "zebra: add a title"), g.userTexts(s.chat))
        assertEquals("Got it.", history.last().text)
        assertEquals(2, g.chatRequests())
    }

    @Test
    fun `two messages sent before the card is back keep their order`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g)
        s.runner.send(s.chat, "zebra one")
        s.runner.send(s.chat, "zebra two")
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()
        g.assertParkedWith(s, listOf("zebra one", "zebra two"))

        s.runner.answer("k1", false)
        idle(s.runner, s.chat)
        runCurrent()
        assertFalse(g.written().exists())
        assertEquals(listOf("save a note", "zebra one", "zebra two"), g.userTexts(s.chat))
    }

    @Test
    fun `sent then stopped, the message waits and the Stop stays, also after Dismiss`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g)
        s.runner.send(s.chat, "zebra: add a title")
        runCurrent()
        s.runner.cancel(s.chat)
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()
        g.assertParkedWith(s, listOf("zebra: add a title"))

        s.runner.resumeAutomatically(s.chat)
        s.runner.dismissParked(s.chat)
        s.runner.states.first { it[s.chat]?.parked == null }
        runCurrent()
        assertEquals(1, g.chatRequests(), "nothing goes by itself after Stop")
        assertEquals(listOf("zebra: add a title"), s.runner.states.value.getValue(s.chat).queued.map { it.text })

        // Send goes on with it.
        s.runner.resume(s.chat)
        idle(s.runner, s.chat)
        assertEquals("Got it.", g.conversations.history(s.chat).last().text)
    }

    @Test
    fun `an edit sent before the card is back is queued as a message, and Dismiss sends it`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g)
        val first = g.conversations.history(s.chat).first { it.role == Role.USER }.id
        val before = g.conversations.history(s.chat)
        assertTrue(s.runner.edit(s.chat, first, "zebra: save two notes"))
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()
        g.assertParkedWith(s, listOf("zebra: save two notes"))
        assertEquals(before, g.conversations.history(s.chat))

        s.runner.dismissParked(s.chat)
        idle(s.runner, s.chat)
        runCurrent()
        assertFalse(g.written().exists())
        assertEquals(listOf("save a note", "zebra: save two notes"), g.userTexts(s.chat))
        assertEquals("Got it.", g.conversations.history(s.chat).last().text)
    }

    @Test
    fun `Continue, Compact now and Rewind before the card is back just don't happen`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g, count = 3)
        val (continued, compacted, rewound) = s.chats
        val first = g.conversations.history(rewound).first { it.role == Role.USER }.id
        s.runner.resume(continued)
        s.runner.compactNow(compacted)
        val rewind = async { runCatching { s.runner.rewind(rewound, first) } }
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()

        runCurrent()
        assertTrue(rewind.isCompleted, "Rewind answered at once")
        val result = rewind.await()
        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        assertNull(result.getOrNull(), "busy, as when a run holds the chat")
        s.chats.forEach { g.assertParkedWith(s, emptyList(), chat = it) }

        s.runner.answer(dev.locus.core.agent.ApprovalKeys.of(rewound, "k1"), true)
        s.runner.states.first { it[rewound]?.running == false && it[rewound]?.parked == null }
        runCurrent()
        assertEquals("hello", g.written().readText())
        assertEquals("Saved.", g.conversations.history(rewound).last().text)
    }

    @Test
    fun `a Telegram message sent before the card is back is queued with its note and its run says it's parked`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g)
        val sent = s.runner.sendRemote(s.chat, "zebra from the phone", ModeNote.telegram())
        val run = assertNotNull(sent as? AgentRunner.RemoteSend.Started)
        val outcome = async { s.runner.awaitRun(run.run) }
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()

        assertEquals(TaskOutcome.PARKED, outcome.await()?.outcome)
        g.assertParkedWith(s, listOf("zebra from the phone"))
        assertEquals(ModeNote.telegram(), s.runner.states.value.getValue(s.chat).queued.single().note)
    }

    @Test
    fun `a chat deleted before the card is back gets nothing queued`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g)
        // Recovery is held after the card is back: another chat's cut-off call waits for the store.
        val other = g.conversations.create(ScriptedProvider.config.id).id
        g.conversations.appendUserMessage(other, "list the files")
        g.conversations.append(dev.locus.core.model.Message("a1", other, Role.ASSISTANT, listOf(dev.locus.core.model.Part.ToolCall("x1", "list_files", "{}")), 1))
        val empty = g.conversations.create(ScriptedProvider.config.id).id
        val unlock = CompletableDeferred<Unit>()
        backgroundScope.launch { g.conversations.adoptForAgent(empty) { unlock.await(); null } }
        runCurrent()
        s.runner.send(s.chat, "zebra: add a title")
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()
        assertEquals("k1", s.runner.states.value.getValue(s.chat).parked?.callId, "the card is back")

        s.runner.forget(s.chat)
        unlock.complete(Unit)
        runCurrent()

        assertTrue(s.runner.states.value[s.chat]?.queued.isNullOrEmpty())
        assertFalse(File(g.context.noBackupFilesDir, "queued/${s.chat}.json").exists())
        assertEquals(listOf("save a note"), g.userTexts(s.chat))
        assertEquals(1, g.chatRequests())
    }
    @Test
    fun `Approve in Needs you and a summary edit before the card is back get their busy answer`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g, count = 2)
        val (approving, editing) = s.chats
        val draft = dev.locus.core.agent.ProposalDraft(approving, "call-9", "write_file", "{}", "Write plan.md", null, emptySet(), emptySet(), null)
        val proposal = g.proposals.record(dev.locus.core.data.needsyou.ProposalOrigin("t", "Morning plan"), draft) as dev.locus.core.agent.ProposalReceipt.Recorded
        val approved = async { runCatching { s.runner.approveProposal(proposal.id) } }
        val edited = async { runCatching { s.runner.editSummary(editing, "no-such-checkpoint", "a summary") } }
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()

        assertTrue(approved.isCompleted && edited.isCompleted)
        assertEquals(ProposalApproval.Busy, approved.await().getOrThrow(), "busy, not cancelled")
        assertEquals(false, edited.await().getOrThrow())
        assertEquals(dev.locus.core.data.needsyou.ProposalStatus.PENDING, g.proposals.get(proposal.id)?.status, "still waiting to be approved")
        s.chats.forEach { g.assertParkedWith(s, emptyList(), chat = it) }
    }

    @Test
    fun `a message whose card was dismissed before it was queued goes at once`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g)
        // Recovery is held after the card is back, on another chat's cut-off call.
        val other = g.conversations.create(ScriptedProvider.config.id).id
        g.conversations.appendUserMessage(other, "list the files")
        g.conversations.append(dev.locus.core.model.Message("a1", other, Role.ASSISTANT, listOf(dev.locus.core.model.Part.ToolCall("x1", "list_files", "{}")), 1))
        val reading = CompletableDeferred<Unit>()
        g.database.beforeTreeRead = { id -> if (id == other) reading.await() }
        s.runner.send(s.chat, "zebra: add a title")
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()
        assertEquals("k1", s.runner.states.value.getValue(s.chat).parked?.callId, "the card is back")

        s.runner.dismissParked(s.chat)
        s.runner.states.first { it[s.chat]?.parked == null }
        runCurrent()
        assertEquals(0, s.runner.activeCount)
        reading.complete(Unit)
        runCurrent()
        s.runner.states.first { it[s.chat]?.running == false && g.chatRequests() == 2 }
        runCurrent()

        assertFalse(g.written().exists())
        assertEquals(listOf("save a note", "zebra: add a title"), g.userTexts(s.chat))
        assertEquals("Got it.", g.conversations.history(s.chat).last().text)
    }

    @Test
    fun `an edit of another app's text queued before the card is back stays that app's`() = runTest {
        val g = graph(this)
        val s = parkedThenStarting(g, note = ModeNote.shared())
        val original = g.conversations.history(s.chat).first { it.role == Role.USER }
        val shared = assertNotNull(ModeNote.anotherAppNote(original))
        assertTrue(s.runner.edit(s.chat, original.id, "zebra: save two notes"))
        runCurrent()
        s.gate.complete(Unit)
        runCurrent()

        g.assertParkedWith(s, listOf("zebra: save two notes"))
        assertEquals(shared, s.runner.states.value.getValue(s.chat).queued.single().note)
    }
}
