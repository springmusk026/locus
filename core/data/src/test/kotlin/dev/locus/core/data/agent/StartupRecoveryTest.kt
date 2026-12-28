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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.advanceTimeBy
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

    private fun TestGraph.answerAll(reply: String = "Done.") {
        http = { request ->
            if (request.url.host == "llm.test") respond(ScriptedProvider.text(reply), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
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

    /** In the message tree, whatever branch the chat shows: [tag]'s cut-off call is answered right after it, and only that. */
    private fun TestGraph.assertRecoveredFirstInTree(tag: String) {
        val children = database.messageRows.filter { it.parentId == "a1$tag" }
        assertEquals(1, children.size, "$tag: ${children.map { it.role }}")
        assertEquals(Role.TOOL.name, children.single().role, tag)
        assertTrue("k1$tag" in children.single().partsJson, tag)
    }

    private var clock = 1_000L

    /** AgentRunner's wait for a deleted chat's run (its FORGET_WAIT_MS). */
    private val forgetWaitMs = 5_000L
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
        // Recovered while the run waited: the turn it ran finished it, so the chat doesn't offer Continue.
        val state = g.runner.states.value.getValue(chat)
        assertFalse(state.interrupted)
        assertTrue(state.noticeNote != RunNote.ClosedMidTask, state.noticeNote.toString())
    }

    @Test
    fun `sends, edits, summaries, rewinds, branch switches and scheduled runs all wait for recovery`() = runTest {
        val g = graph()
        // Long enough to be a summary, so Summarise from here leaves a draft.
        val reply = "Listed the files: notes.md, plan.md and a hidden .env, nothing else in the folder."
        g.answerAll(reply)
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
        assertEquals(reply, scheduled.await().answer)
        rewind.await()
        chats.values.forEach { idleOf(runner, it) }

        // Every cut-off call was answered right after it, before anything these wrote.
        chats.keys.forEach { g.assertRecoveredFirstInTree(it) }
        assertRecoveredFirst(g.conversations.history(chats.getValue("send")), "send")
        assertRecoveredFirst(g.conversations.history(chats.getValue("scheduled")), "scheduled")
        assertTrue(g.conversations.activeLeaf(chats.getValue("branch")) != edited)
        assertRecoveredFirst(g.conversations.history(chats.getValue("branch")), "branch")
        assertEquals(reply, g.conversations.history(chats.getValue("send")).last().text)
        assertEquals(reply, g.conversations.history(chats.getValue("edit")).last().text)
        // Summarise from here read the recovered transcript and left its draft.
        val summary = runner.states.value.getValue(chats.getValue("summary"))
        assertNull(summary.errorNote, summary.errorNote.toString())
        assertEquals(reply, summary.summaryDraft?.checkpoint?.summary)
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
    fun `a chat deleted while its stopped run waits for recovery gets nothing written`() = runTest {
        val g = graph()
        val chat = g.cutOffChat("gone")
        val gate = CompletableDeferred<Unit>()
        val runner = g.runner
        runner.beforeRecovery = { gate.await() }
        runner.send(chat, "and the hidden ones")
        runCurrent()

        // Deleting the chat stops its run, waits for it as long as it does, then deletes the rows.
        val deleting = async {
            runner.forget(chat)
            g.conversations.delete(chat)
        }
        advanceTimeBy(forgetWaitMs + 1)
        runCurrent()
        assertTrue(deleting.isCompleted)
        gate.complete(Unit)
        runCurrent()
        while (runner.activeCount > 0) delay(5)
        runCurrent()

        assertNull(g.conversations.get(chat))
        assertTrue(g.database.messageRows.none { it.conversationId == chat && "and the hidden ones" in it.partsJson })
    }

    @Test
    fun `a recovery cancelled before it started still lets everything run`() = runTest {
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val g = TestGraph(scope, settings, dispatcher = StandardTestDispatcher(testScheduler)).also { it.answerAll() }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        // The scope goes before recovery's first line ran.
        scope.cancel()

        val run = withTimeoutOrNull(60_000) { runCatching { runner.runInBackground(chat, "check the files") } }
        assertNotNull(run, "everything would wait for recovery forever")
    }

    @Test
    fun `stopped before its job first ran, a send keeps its message and frees the chat`() = runTest {
        val g = graph()
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "hello")
        // Stop before the job had its first turn on the thread.
        runner.cancel(chat)
        runCurrent()
        while (runner.activeCount > 0) delay(5)
        runCurrent()

        assertFalse(runner.states.value.getValue(chat).running)
        assertEquals(listOf("hello"), g.conversations.history(chat).map { it.userText })
        assertEquals(0, g.chatRequests())
        assertNotNull(runner.sendFromApp(chat, "again", "[note]"))
        idleOf(runner, chat)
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
    fun `startup reads in full only the chats whose last turn may not have finished`() = runTest {
        val g = graph()
        // Fifty chats that ended on a finished reply, as most do.
        repeat(50) { i ->
            val chat = g.conversations.create(ScriptedProvider.config.id).id
            g.conversations.appendUserMessage(chat, "hello $i")
            g.conversations.append(assistant(chat, "r$i", Part.Text("Hello.")))
        }
        val cut = g.cutOffChat()
        // Killed before the model answered at all.
        val unanswered = g.conversations.create(ScriptedProvider.config.id).id
        g.conversations.appendUserMessage(unanswered, "what's the weather")
        val before = g.database.treeRowReads
        val runner = g.runner
        runCurrent()

        // Only the cut-off chat's two messages and the unanswered chat's one (all 103 were read before).
        assertEquals(3, g.database.treeRowReads - before)
        assertRecoveredFirst(g.conversations.history(cut))
        assertTrue(runner.states.value.getValue(cut).interrupted)
        assertTrue(runner.states.value.getValue(unanswered).interrupted)
        assertEquals(1, runner.states.value.count { it.value.interrupted && it.key != unanswered })
    }

    @Test
    fun `a chat left unfinished is read in full once, not at every start, until someone writes in it`() = runTest {
        val g = graph()
        val unanswered = g.conversations.create(ScriptedProvider.config.id).id
        g.conversations.appendUserMessage(unanswered, "what's the weather")
        // A stopped tool: answered already, so there's nothing to add to it.
        val stopped = g.cutOffChat()
        g.conversations.append(Message("t1", stopped, Role.TOOL, listOf(Part.ToolResult("k1", "list_files", "notes.md")), clock++))
        val cut = g.cutOffChat("c")

        suspend fun start(): Pair<AgentRunner, Int> {
            val before = g.database.treeRowReads
            val runner = g.newRunner()
            runCurrent()
            return runner to g.database.treeRowReads - before
        }
        assertEquals(6, start().second)
        // The cut-off chat's call was answered by that start, so its new end is read once more; the others aren't.
        assertEquals(3, start().second)
        val (runner, read) = start()
        assertEquals(0, read)
        for (chat in listOf(unanswered, stopped, cut)) assertTrue(runner.states.value.getValue(chat).interrupted)

        g.conversations.append(assistant(unanswered, "s1", Part.ToolCall("k9", "list_files", "{}")))
        val (after, readAfter) = start()
        assertEquals(2, readAfter)
        assertTrue(g.conversations.history(unanswered).last().toolResults.any { it.callId == "k9" })
        assertTrue(after.states.value.getValue(unanswered).interrupted)
    }

    @Test
    fun `a chat ending on a compaction checkpoint or a tool result is still recovered`() = runTest {
        val g = graph()
        val compacted = g.cutOffChat("c")
        g.conversations.append(assistant(compacted, "cp", Part.Checkpoint("Listed files so far.", 2)))
        val answered = g.conversations.create(ScriptedProvider.config.id).id
        g.conversations.appendUserMessage(answered, "list the files")
        g.conversations.append(assistant(answered, "a1", Part.ToolCall("k1", "list_files", "{}")))
        g.conversations.append(Message("t1", answered, Role.TOOL, listOf(Part.ToolResult("k1", "list_files", "notes.md")), clock++))
        val runner = g.runner
        runCurrent()

        assertTrue(runner.states.value.getValue(compacted).interrupted)
        assertTrue(runner.states.value.getValue(answered).interrupted)
        assertTrue(g.database.messageRows.any { it.conversationId == compacted && it.role == Role.TOOL.name && "k1c" in it.partsJson })
    }

    @Test
    fun `startup reads and decodes nothing of imported chats`() = runTest {
        val g = graph()
        // Imported archives end on a reply and on a call alike: none is looked at, by id, as before.
        repeat(20) { i -> g.importChat(ChatImportSource.CLAUDE, "abc$i", "Notes $i", listOf("Hi", "Hello")) }
        val tail = g.importChat(ChatImportSource.CLAUDE, "tail", "Tail", listOf("Hi"))
        g.conversations.append(assistant(tail, "ia1", Part.ToolCall("ik1", "read_file", "{}")))
        val own = g.cutOffChat()
        val trees = g.database.treeRowReads
        val leaves = g.database.leafRowReads
        val runner = g.runner
        runCurrent()

        // Only the user's own cut-off chat: its leaf, then its two messages.
        assertEquals(1, g.database.leafRowReads - leaves)
        assertEquals(2, g.database.treeRowReads - trees)
        assertRecoveredFirst(g.conversations.history(own))
        assertFalse(runner.states.value[tail]?.interrupted == true)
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
