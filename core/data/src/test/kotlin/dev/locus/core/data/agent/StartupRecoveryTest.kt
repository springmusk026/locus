package dev.locus.core.data.agent

import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentStatus
import dev.locus.core.model.SubagentTools
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
 * What the runner tidies when the app starts after being killed: saved queued messages (of deleted chats,
 * or already in their chat), imported chats (left alone), and a parent cut off in agent_send to a helper
 * that had finished its own turn. Pinned before AgentRunner.recoverInterrupted is split (#359).
 */
class StartupRecoveryTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun TestGraph.answerAll() {
        http = { request ->
            if (request.url.host == "llm.test") respond(ScriptedProvider.text("Done."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            else respond("", HttpStatusCode.NotFound)
        }
    }

    private fun TestScope.graph() = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler)).also { it.answerAll() }

    /** Until the chat shows idle and no run holds any slot. */
    private suspend fun TestScope.idleOf(runner: AgentRunner, chat: String) {
        runCurrent()
        runner.states.first { it[chat]?.running != true }
        while (runner.activeCount > 0) delay(5)
        runCurrent()
    }

    private fun TestGraph.chatRequests() = synchronized(requests) { requests.count { it.url.host == "llm.test" } }

    /** A chat the killed process left mid-call: its last reply ([tag]'s "a1") calls a tool that never answered. */
    private suspend fun TestGraph.cutOffChat(tag: String = ""): String {
        val chat = conversations.create(ScriptedProvider.config.id).id
        conversations.appendUserMessage(chat, "list the files")
        conversations.append(assistant(chat, "a1$tag", Part.ToolCall("k1$tag", "list_files", "{}")))
        return chat
    }

    /** The cut-off call is answered right after it, before anything sent at startup. */
    private fun assertRecoveredFirst(history: List<Message>, tag: String = "") {
        val call = history.indexOfFirst { it.id == "a1$tag" }
        val result = history.indexOfFirst { m -> m.toolResults.any { it.callId == "k1$tag" } }
        assertEquals(call + 1, result, history.joinToString { "${it.role}:${it.id}" })
    }

    private var clock = 1_000L
    private fun assistant(chat: String, id: String, vararg parts: Part) = Message(id, chat, Role.ASSISTANT, parts.toList(), clock++)

    @Test
    fun `a message sent while the app starts waits until the cut-off call is answered`() = runTest {
        val g = graph()
        val chat = g.cutOffChat()
        // Sent before startup recovery has had a chance to run.
        g.runner.send(chat, "and the hidden ones")
        idleOf(g.runner, chat)

        val history = g.conversations.history(chat)
        assertRecoveredFirst(history)
        assertEquals("and the hidden ones", history.last { it.role == Role.USER }.userText)
        assertEquals("Done.", history.last().text)
    }

    @Test
    fun `sends, edits, summaries, rewinds, branch switches and scheduled runs all wait for recovery`() = runTest {
        val g = graph()
        val chats = listOf("send", "edit", "summary", "rewind", "branch", "scheduled").associateWith { g.cutOffChat(it) }
        val firstUser = chats.mapValues { (_, chat) -> g.conversations.history(chat).first { it.role == Role.USER }.id }
        // The branch chat shows an edit of its first message; the switch goes back to the cut-off branch.
        val edited = g.conversations.appendUserMessage(chats.getValue("branch"), "list the folders", replacing = firstUser.getValue("branch")).id
        val before = chats.mapValues { (_, chat) -> g.conversations.history(chat) }
        val leaves = chats.mapValues { (_, chat) -> g.conversations.activeLeaf(chat) }
        val gate = CompletableDeferred<Unit>()
        val runner = g.runner
        runner.beforeRecovery = { gate.await() }

        runner.send(chats.getValue("send"), "and the hidden ones")
        assertTrue(runner.edit(chats.getValue("edit"), firstUser.getValue("edit"), "list every file"))
        runner.summariseFrom(chats.getValue("summary"), firstUser.getValue("summary"), null)
        val rewind = async { runner.rewind(chats.getValue("rewind"), firstUser.getValue("rewind")) }
        runner.switchBranch(chats.getValue("branch"), "a1branch")
        val scheduled = async { runner.runInBackground(chats.getValue("scheduled"), "check the files") }
        runCurrent()

        // Recovery is held: nothing was written, asked or moved.
        chats.forEach { (tag, chat) -> assertEquals(before.getValue(tag), g.conversations.history(chat), tag) }
        chats.forEach { (tag, chat) -> assertEquals(leaves.getValue(tag), g.conversations.activeLeaf(chat), tag) }
        assertEquals(0, g.chatRequests())
        assertFalse(rewind.isCompleted)
        assertFalse(scheduled.isCompleted)

        gate.complete(Unit)
        assertEquals("Done.", scheduled.await().answer)
        rewind.await()
        chats.values.forEach { idleOf(runner, it) }

        assertRecoveredFirst(g.conversations.history(chats.getValue("send")), "send")
        assertRecoveredFirst(g.conversations.history(chats.getValue("scheduled")), "scheduled")
        assertTrue(g.conversations.activeLeaf(chats.getValue("branch")) != edited)
        assertRecoveredFirst(g.conversations.history(chats.getValue("branch")), "branch")
        // The send and the edit ran after recovery, and Summarise from here ended one way or the other.
        assertEquals("Done.", g.conversations.history(chats.getValue("send")).last().text)
        assertEquals("Done.", g.conversations.history(chats.getValue("edit")).last().text)
        val summary = runner.states.value.getValue(chats.getValue("summary"))
        assertTrue(summary.errorNote != null || summary.summaryDraft != null, summary.toString())
    }

    @Test
    fun `a recovery that fails still lets runs start`() = runTest {
        val errors = mutableListOf<Throwable>()
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]) + CoroutineExceptionHandler { _, e -> errors += e })
        val g = TestGraph(scope, settings, dispatcher = StandardTestDispatcher(testScheduler)).also { it.answerAll() }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runner.beforeRecovery = { throw IllegalStateException("database closed") }

        runner.send(chat, "hello")
        idleOf(runner, chat)

        assertEquals("Done.", g.conversations.history(chat).last().text)
        // The failure goes to the app scope's handler (Diagnostics), as before.
        assertEquals("database closed", errors.single().message)
    }

    @Test
    fun `a run stopped while it waits for recovery keeps the message, frees its chat and never runs`() = runTest {
        val g = graph()
        val chat = g.cutOffChat("stop")
        val edited = g.cutOffChat("edit")
        val other = g.cutOffChat("worker")
        val before = g.conversations.history(chat)
        val firstUser = g.conversations.history(edited).first { it.role == Role.USER }.id
        val gate = CompletableDeferred<Unit>()
        val runner = g.runner
        runner.beforeRecovery = { gate.await() }

        runner.send(chat, "and the hidden ones")
        assertTrue(runner.edit(edited, firstUser, "list every file"))
        // A scheduled run's worker cancelled meanwhile (WorkManager stopped it).
        val worker = async { runner.runInBackground(other, "check the files") }
        runCurrent()
        assertTrue(runner.states.value.getValue(chat).running)
        runner.cancel(chat)
        runner.cancel(edited)
        worker.cancel()
        runCurrent()
        assertFalse(runner.states.value[other]?.scheduled == true)
        gate.complete(Unit)
        idleOf(runner, chat)
        idleOf(runner, edited)

        assertFalse(runner.states.value.getValue(chat).running)
        assertEquals(0, runner.activeCount)
        // Stopped before it started, as Stop leaves a run that hadn't asked yet: the message is in the chat, after
        // recovery's answer, and nothing was asked.
        val after = g.conversations.history(chat)
        assertEquals(before, after.take(before.size))
        assertEquals(listOf("k1stop"), after[before.size].toolResults.map { it.callId })
        assertEquals("and the hidden ones", after.last().userText)
        assertEquals(before.size + 2, after.size)
        // The edit is kept too, as the branch shown.
        assertEquals("list every file", g.conversations.history(edited).last().userText)
        assertEquals(0, g.chatRequests())
        // The worker's chat is free: a new run takes it at once.
        assertNotNull(runner.sendFromApp(other, "check again", "[note]"))
        idleOf(runner, other)
        assertRecoveredFirst(g.conversations.history(other), "worker")
    }

    @Test
    fun `saved queued messages of deleted chats and those already sent are dropped, the rest wait`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.conversations.create(null).id
        // What the killed process left on disk.
        val saved = MessageQueue(File(g.context.noBackupFilesDir, "queued"))
        saved.add("deleted-chat", "for a chat that's gone")
        val sent = saved.add(chat, "already in the chat")
        val waiting = saved.add(chat, "still waiting")
        g.conversations.append(Message(sent.id, chat, Role.USER, listOf(Part.Text(sent.text)), clock++))
        val runner = g.runner
        runCurrent()

        assertEquals(listOf(waiting.id), runner.states.value.getValue(chat).queued.map { it.id })
        assertNull(runner.states.value["deleted-chat"]?.queued?.takeIf { it.isNotEmpty() })
        assertEquals(listOf(sent.id), g.conversations.history(chat).map { it.id })
    }

    @Test
    fun `an imported chat is left as it is`() = runTest {
        val g = TestGraph(backgroundScope)
        val chat = g.importChat(ChatImportSource.CLAUDE, "abc", "Notes", listOf("Hi", "Hello"))
        g.conversations.append(assistant(chat, "a1", Part.ToolCall("k1", "read_file", "{}")))
        val before = g.conversations.history(chat).map { it.id }
        val runner = g.runner
        runCurrent()

        assertEquals(before, g.conversations.history(chat).map { it.id })
        assertFalse(runner.states.value[chat]?.interrupted == true)
    }

    @Test
    fun `a parent cut off in agent_send is told which helper it was, and a helper without open calls is only marked`() = runTest {
        val g = TestGraph(backgroundScope)
        val repo = g.conversations
        val parent = repo.create(null).id
        repo.appendUserMessage(parent, "ask the researcher again")
        repo.createHelper("helper", parent, "spawn1", "researcher", "Researcher #1", null, null, "system")
        repo.append(Message("hu", "helper", Role.USER, listOf(Part.Text("task")), clock++))
        repo.append(assistant("helper", "h1", Part.Text("Found it.")))
        repo.append(assistant(parent, "p1", Part.ToolCall("send1", SubagentTools.SEND, """{"agent_id":"helper","message":"more"}""")))
        val runner = g.runner
        runCurrent()

        assertEquals(SubagentStatus.INTERRUPTED, repo.get("helper")?.agentStatus)
        assertEquals(listOf("hu", "h1"), repo.history("helper").map { it.id })
        val result = repo.history(parent).last().toolResults.single()
        assertEquals("send1", result.callId)
        assertTrue("helper" in result.content && "Researcher #1" in result.content, result.content)
        assertTrue(runner.states.value.getValue(parent).interrupted)
    }
}
