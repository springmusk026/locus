package dev.locus.feature.chat

import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalShortened
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.Steps
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What All chats' selection does to the chats (docs/design/chat-selection.md): deleting several at once (running,
 * locked and coding-agent chats included, each stopped and forgotten as a single delete is, their notices taken
 * down), pinning them, and exporting them without the locked ones. The real runner and agents over TestGraph.
 */
class BulkChatsTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private companion object {
        const val NOT_KEPT = "(The full text is gone.)"
    }

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val drafts: ChatDrafts, val lock: AppLock, val cleared: MutableList<String>, val vm: ConversationsViewModel)

    private fun TestScope.fixture(appScope: kotlinx.coroutines.CoroutineScope? = null): Fixture {
        // With Steps, which stop nothing here, the queue's files go on the test's own time: a delete ends with them.
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler), steps = Steps())
        val drafts = ChatDrafts(dir = null)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val cleared = mutableListOf<String>()
        val vm = host.add(
            ConversationsViewModel(
                g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository,
                appLock = lock, browser = g.browser, drafts = drafts, external = g.externalAgents,
                notices = { ids -> cleared += ids }, appScope = appScope,
            ),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return Fixture(g, drafts, lock, cleared, vm)
    }

    private suspend fun ConversationsViewModel.ready(until: (ConversationsUiState.Ready) -> Boolean = { true }) =
        uiState.first { it is ConversationsUiState.Ready && until(it) } as ConversationsUiState.Ready

    private suspend fun TestGraph.chat(title: String, text: String): String {
        val id = conversations.create(ScriptedProvider.config.id).id
        conversations.appendUserMessage(id, text)
        conversations.rename(id, title)
        return id
    }

    private suspend fun TestGraph.agentChat(title: String, said: String): String {
        val id = externalAgents.create("claude-acp", projectId = null, hostId = null)
        conversations.rename(id, title)
        val transcript = ExternalTranscript(listOf(ExternalItem.User("u0", said, 1), ExternalItem.Agent("a1", "Fixed the build.")), next = 2)
        database.externalAgentChatDao.setTranscript(id, transcript.encode(), 5)
        return id
    }

    /** A model reply that waits for [hold], so the run stays running until the test lets it go. */
    private fun TestGraph.heldReply(hold: CompletableDeferred<Unit>, asked: CompletableDeferred<Unit>) {
        var first = true
        http = { request ->
            if (request.url.host == "llm.test" && first) {
                first = false
                asked.complete(Unit)
                hold.await()
                respond(ScriptedProvider.toolCall("call_1", "read_file", """{"path":"notes.md"}"""), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond(ScriptedProvider.text("Read it."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
    }

    @Test
    fun `deleting several stops a running one, closes an agent's, takes a locked one, and leaves the rest`() = runTest {
        val f = fixture()
        val g = f.graph
        g.workspace.resolve("notes.md").writeText("buy milk")
        val hold = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        g.heldReply(hold, asked)
        val running = g.conversations.create(settings.defaultProviderId).id
        g.runner.send(running, "read my notes")
        asked.await()
        assertTrue(g.runner.states.value[running]?.running == true)
        val agent = g.agentChat("Build fix", "the gradle daemon died")
        val diary = g.chat("My diary", "dear diary")
        f.lock.setChatLocked(diary, true)
        val kept = g.chat("Groceries", "milk")
        f.drafts.set(running, "and the receipts")
        f.drafts.set(diary, "secret")
        val before = f.vm.ready { s -> s.rows.size == 4 && s.rows.any { it.redacted } }
        assertTrue(before.rows.single { it.conversation.id == diary }.redacted, "deleted while still locked, as a single delete may be")

        val done = f.vm.deleteAll(listOf(running, agent, diary))
        runCurrent()
        hold.complete(Unit)
        advanceUntilIdle()
        assertEquals(3, done.await(), "the screen's message counts what went")

        assertEquals(listOf(kept), f.vm.ready { it.rows.size == 1 }.rows.map { it.conversation.id })
        assertNull(g.conversations.get(running))
        assertNull(g.conversations.get(agent))
        assertNull(g.conversations.get(diary))
        assertNull(g.database.externalAgentChatDao.get(agent), "the agent chat went through ExternalAgents")
        assertFalse(running in g.runner.states.value, "the run was stopped and forgotten")
        assertNull(f.drafts.get(running))
        assertNull(f.drafts.get(diary))
        assertFalse(diary in f.lock.status.value!!.settings.lockedChats, "the lock forgets a deleted chat")
        assertEquals(setOf(running, agent, diary), f.cleared.toSet(), "their finished and continue notices go")
        assertNotNull(g.conversations.get(kept))
    }

    @Test
    fun `a delete touches only listed chats`() = runTest {
        val f = fixture()
        val kept = f.graph.chat("Groceries", "milk")
        f.vm.ready { it.rows.size == 1 }

        val done = f.vm.deleteAll(listOf("not-a-chat"))
        advanceUntilIdle()
        assertEquals(0, done.await())

        assertNotNull(f.graph.conversations.get(kept))
        assertTrue(f.cleared.isEmpty())
    }

    @Test
    fun `pin pins every selected chat and unpin unpins them`() = runTest {
        val f = fixture()
        val a = f.graph.chat("A", "one")
        val b = f.graph.chat("B", "two")
        val c = f.graph.chat("C", "three")
        f.vm.ready { it.rows.size == 3 }

        f.vm.setPinned(listOf(a, b), true)
        val pinned = f.vm.ready { s -> s.rows.count { it.conversation.pinned } == 2 }
        assertEquals(setOf(a, b), pinned.rows.filter { it.conversation.pinned }.map { it.conversation.id }.toSet())

        f.vm.setPinned(listOf(a, b), false)
        f.vm.ready { s -> s.rows.none { it.conversation.pinned } }
        assertNotNull(f.graph.conversations.get(c))
    }

    @Test
    fun `an export takes each chat's words, an agent's with its name, and never a locked chat's`() = runTest {
        val f = fixture()
        val own = f.graph.chat("Trip", "flights to lisbon")
        val agent = f.graph.agentChat("Build fix", "the gradle daemon died")
        val diary = f.graph.chat("My diary", "dear diary")
        f.lock.setChatLocked(diary, true)
        f.vm.ready { s -> s.rows.size == 3 && s.rows.any { it.redacted } }

        val chats = f.vm.exportChats(listOf(own, agent, diary, "gone"), NOT_KEPT)

        assertEquals(listOf("Trip", "Build fix"), chats.map { it.title }, "the locked chat is left out even when asked for")
        val trip = chats[0]
        assertNull(trip.replier)
        assertTrue(trip.items.filterIsInstance<ChatItem.User>().any { it.text.contains("flights to lisbon") })
        val build = chats[1]
        assertEquals("Claude", build.replier)
        assertTrue(build.items.filterIsInstance<ChatItem.User>().any { it.text.contains("gradle daemon") })
        assertTrue(build.items.filterIsInstance<ChatItem.Assistant>().any { it.text == "Fixed the build." })
        assertTrue(chats.flatMap { it.items }.none { (it as? ChatItem.User)?.text?.contains("dear diary") == true })

        assertEquals(setOf(own, agent), f.vm.exportable(listOf(own, agent, diary)), "checked again before the files are handed on")

        f.lock.unlocked()
        f.vm.ready { s -> s.rows.none { it.redacted } }
        assertEquals(listOf("My diary"), f.vm.exportChats(listOf(diary), NOT_KEPT).map { it.title }, "once unlocked it can be exported")
    }

    // ---- An undoable delete: staged (hidden), then undone or committed

    @Test
    fun `a staged delete hides the chats from the list but keeps them, and undo brings them back untouched`() = runTest {
        val f = fixture()
        val a = f.graph.chat("A", "one")
        val b = f.graph.chat("B", "two")
        val kept = f.graph.chat("C", "three")
        f.drafts.set(a, "half a thought")
        f.vm.ready { it.rows.size == 3 }
        runCurrent()

        assertEquals(setOf(a, b), f.vm.stageDelete(listOf(a, b)).toSet())

        assertEquals(listOf(kept), f.vm.ready { it.rows.size == 1 }.rows.map { it.conversation.id })
        assertNotNull(f.graph.conversations.get(a), "the rows are still in the database")
        assertNotNull(f.graph.conversations.get(b))
        assertEquals("half a thought", f.drafts.get(a))
        // Only their notices went (#669): a tap on one would open a chat that's going.
        assertEquals(listOf(a, b), f.cleared, "nothing else was cleaned yet")

        f.vm.undoDelete(listOf(a, b))
        assertEquals(setOf(a, b, kept), f.vm.ready { it.rows.size == 3 }.rows.map { it.conversation.id }.toSet())
        assertEquals("half a thought", f.drafts.get(a), "the draft is kept")
        assertEquals(listOf(a, b), f.cleared, "undo cleans nothing")
    }

    @Test
    fun `committing a staged delete deletes the chats and clears their drafts, lock entries and notices`() = runTest {
        val f = fixture()
        val diary = f.graph.chat("My diary", "dear diary")
        f.lock.setChatLocked(diary, true)
        val other = f.graph.chat("Trip", "lisbon")
        val kept = f.graph.chat("Groceries", "milk")
        f.drafts.set(other, "and the hotel")
        f.vm.ready { it.rows.size == 3 }
        runCurrent()
        assertEquals(2, f.vm.stageDelete(listOf(diary, other)).size)

        val done = f.vm.commitDelete(listOf(diary, other))
        advanceUntilIdle()

        assertEquals(2, done.await())
        // The lock's state follows the settings.
        runCurrent()
        assertNull(f.graph.conversations.get(diary))
        assertNull(f.graph.conversations.get(other))
        assertNotNull(f.graph.conversations.get(kept))
        assertNull(f.drafts.get(other))
        assertFalse(diary in f.lock.status.value!!.settings.lockedChats)
        assertEquals(setOf(diary, other), f.cleared.toSet())
        assertEquals(listOf(kept), f.vm.ready { it.rows.size == 1 }.rows.map { it.conversation.id })
    }

    @Test
    fun `a commit after an undo deletes nothing`() = runTest {
        val f = fixture()
        val a = f.graph.chat("A", "one")
        f.vm.ready { it.rows.size == 1 }
        runCurrent()
        f.vm.stageDelete(listOf(a))
        f.vm.undoDelete(listOf(a))

        val done = f.vm.commitDelete(listOf(a))
        advanceUntilIdle()

        assertEquals(0, done.await())
        assertNotNull(f.graph.conversations.get(a))
        assertEquals(listOf(a), f.vm.ready { it.rows.size == 1 }.rows.map { it.conversation.id })
    }

    @Test
    fun `staging ignores chats that aren't listed and chats already staged`() = runTest {
        val f = fixture()
        val a = f.graph.chat("A", "one")
        f.vm.ready { it.rows.size == 1 }
        runCurrent()

        assertEquals(listOf(a), f.vm.stageDelete(listOf("not-a-chat", a, a)))
        assertEquals(emptyList(), f.vm.stageDelete(listOf(a)), "already staged")
        assertEquals(0, f.vm.commitDelete(listOf("not-a-chat")).await())
        assertNotNull(f.graph.conversations.get(a))
    }

    @Test
    fun `a staged delete is committed by the backstop when its message was lost, with no commit asked for, even after the model is cleared`() = runTest {
        val f = fixture(appScope = backgroundScope)
        val a = f.graph.chat("A", "one")
        val kept = f.graph.chat("B", "two")
        f.drafts.set(a, "unsent")
        f.vm.ready { it.rows.size == 2 }
        runCurrent()
        f.vm.stageDelete(listOf(a))

        // Leaving the screen (or a rotation's lost snackbar) neither commits early nor cancels the window.
        host.clear()
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS - 1_000)
        runCurrent()
        assertNotNull(f.graph.conversations.get(a), "not before the window ends")

        advanceTimeBy(2_000)
        runCurrent()
        // The delete runs on the application scope, partly on real threads: wait for the list to lose the chat.
        f.graph.conversations.listed.first { list -> list.none { it.id == a } }
        assertNull(f.graph.conversations.get(a))
        assertNotNull(f.graph.conversations.get(kept))
        // What is kept beside the rows goes right after them.
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (f.drafts.get(a) != null) delay(5) } }
    }

    @Test
    fun `an undo after the commit brings back nothing`() = runTest {
        val f = fixture()
        val a = f.graph.chat("A", "one")
        f.vm.ready { it.rows.size == 1 }
        runCurrent()
        f.vm.stageDelete(listOf(a))
        val done = f.vm.commitDelete(listOf(a))
        advanceUntilIdle()
        assertEquals(1, done.await())

        assertEquals(emptySet(), f.vm.undoDelete(listOf(a)))
        assertNull(f.graph.conversations.get(a))
    }

    @Test
    fun `a delete that throws lists the chats again and says they failed`() = runTest {
        val staged = StagedDeletes(
            scope = backgroundScope,
            listed = { setOf("a", "b") },
            working = { emptySet() },
            delete = { error("database is locked") },
        )
        val outcomes = mutableListOf<DeleteOutcome>()
        backgroundScope.launch { staged.outcomes.collect { outcomes += it } }
        runCurrent()
        assertEquals(listOf("a", "b"), staged.stage(listOf("a", "b"), setOf("a", "b")))

        val done = staged.commit(listOf("a", "b"))
        advanceUntilIdle()

        assertEquals(0, done.await())
        assertEquals(emptySet(), staged.hidden.value)
        assertEquals(listOf(DeleteOutcome(failed = 2, keptWorking = 0)), outcomes)
        // Not stuck as committed: they can be staged and deleted again.
        assertEquals(listOf("a", "b"), staged.stage(listOf("a", "b"), setOf("a", "b")))
    }

    @Test
    fun `an undo before the window ends keeps the chats after it`() = runTest {
        val f = fixture(appScope = backgroundScope)
        val a = f.graph.chat("A", "one")
        f.vm.ready { it.rows.size == 1 }
        runCurrent()
        f.vm.stageDelete(listOf(a))
        advanceTimeBy(5_000)

        f.vm.undoDelete(listOf(a))
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS * 2)
        advanceUntilIdle()

        assertNotNull(f.graph.conversations.get(a))
        assertEquals(listOf(a), f.vm.ready { it.rows.size == 1 }.rows.map { it.conversation.id })
        assertEquals(listOf(a), f.cleared, "nothing was cleaned but the notices taken down as it was staged")
    }

    @Test
    fun `the message's commit and the window's share one delete, and both count the chat as deleted`() = runTest {
        val f = fixture(appScope = backgroundScope)
        val a = f.graph.chat("A", "one")
        val outcomes = mutableListOf<DeleteOutcome>()
        backgroundScope.launch { f.vm.deleteOutcomes.collect { outcomes += it } }
        f.vm.ready { it.rows.size == 1 }
        runCurrent()
        f.vm.stageDelete(listOf(a))
        assertEquals(listOf(a), f.cleared, "its notices go as it's staged")
        f.cleared.clear()

        val dismissed = f.vm.commitDelete(listOf(a))
        val again = f.vm.commitDelete(listOf(a))
        advanceUntilIdle()
        f.graph.conversations.listed.first { list -> list.none { it.id == a } }
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS * 2)
        advanceUntilIdle()

        assertEquals(1, dismissed.await())
        assertEquals(1, again.await())
        assertEquals(1, f.vm.commitDelete(listOf(a)).await(), "one already deleted counts as deleted")
        // deleteNow clears a chat's notices twice (before and after): once each means it ran once.
        assertEquals(listOf(a, a), f.cleared)
        assertTrue(outcomes.isEmpty(), "no failure is reported")
        assertNull(f.graph.conversations.get(a))
    }

    @Test
    fun `a staged chat that starts working is kept, listed again, and the message says so`() = runTest {
        val f = fixture(appScope = backgroundScope)
        val g = f.graph
        g.workspace.resolve("notes.md").writeText("buy milk")
        val a = g.chat("A", "one")
        val b = g.chat("B", "two")
        val outcomes = mutableListOf<DeleteOutcome>()
        backgroundScope.launch { f.vm.deleteOutcomes.collect { outcomes += it } }
        f.vm.ready { it.rows.size == 2 }
        runCurrent()
        assertEquals(setOf(a, b), f.vm.stageDelete(listOf(a, b)).toSet())
        val hold = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        g.heldReply(hold, asked)
        g.runner.send(a, "read my notes")
        asked.await()
        assertTrue(g.runner.states.value[a]?.running == true)

        val done = f.vm.commitDelete(listOf(a, b))
        runCurrent()
        g.conversations.listed.first { list -> list.none { it.id == b } }
        assertEquals(1, done.await(), "only the idle one went")

        assertNotNull(g.conversations.get(a), "stopping its run can't be undone, so it stays")
        assertTrue(g.runner.states.value[a]?.running == true, "its run wasn't stopped")
        assertEquals(listOf(a), f.vm.ready { s -> s.rows.any { it.conversation.id == a } }.rows.map { it.conversation.id })
        assertEquals(listOf(DeleteOutcome(failed = 0, keptWorking = 1)), outcomes)
        hold.complete(Unit)
        advanceUntilIdle()
    }

    // ---- #669: a staged chat the user goes back to

    @Test
    fun `staging takes the chats' notices down at once, so a tap can't open a chat that's going`() = runTest {
        val f = fixture()
        val a = f.graph.chat("A", "one")
        val kept = f.graph.chat("B", "two")
        f.vm.ready { it.rows.size == 2 }
        runCurrent()

        f.vm.stageDelete(listOf(a, "not-a-chat"))

        assertEquals(listOf(a), f.cleared, "only the chat staged")
        assertNotNull(f.graph.conversations.get(a), "nothing else happened yet")
        assertNotNull(f.graph.conversations.get(kept))
    }

    @Test
    fun `a staged chat given a new draft is kept at the commit, listed again, and the message says it was opened`() = runTest {
        val f = fixture(appScope = backgroundScope)
        val a = f.graph.chat("A", "one")
        val b = f.graph.chat("B", "two")
        val c = f.graph.chat("C", "three")
        f.drafts.set(c, "left as it was")
        val outcomes = mutableListOf<DeleteOutcome>()
        backgroundScope.launch { f.vm.deleteOutcomes.collect { outcomes += it } }
        f.vm.ready { it.rows.size == 3 }
        runCurrent()
        assertEquals(3, f.vm.stageDelete(listOf(a, b, c)).size)
        // Opened from its notification and typed in, then left.
        f.drafts.set(a, "wait, one more thing")

        val done = f.vm.commitDelete(listOf(a, b, c))
        advanceUntilIdle()
        f.graph.conversations.listed.first { list -> list.none { it.id == b || it.id == c } }

        assertEquals(2, done.await())
        assertNotNull(f.graph.conversations.get(a), "kept, with its draft")
        assertEquals("wait, one more thing", f.drafts.get(a))
        assertNull(f.graph.conversations.get(c), "a draft it already had when staged doesn't keep it")
        assertEquals(listOf(a), f.vm.ready { s -> s.rows.any { it.conversation.id == a } }.rows.map { it.conversation.id })
        assertEquals(listOf(DeleteOutcome(failed = 0, keptWorking = 0, keptInUse = 1)), outcomes)
    }

    // ---- #675: a deleted chat that comes back

    @Test
    fun `a chat deleted with Undo that comes back with the same id is listed and can be deleted again`() = runTest {
        val f = fixture()
        val g = f.graph
        val a = g.chat("Imported", "from the archive")
        val kept = g.chat("B", "two")
        val row = assertNotNull(g.database.conversationDao.get(a))
        f.vm.ready { it.rows.size == 2 }
        runCurrent()
        f.vm.stageDelete(listOf(a))
        assertEquals(1, f.vm.commitDelete(listOf(a)).also { advanceUntilIdle() }.await())
        g.conversations.listed.first { list -> list.none { it.id == a } }
        runCurrent()
        assertEquals(listOf(kept), f.vm.ready { it.rows.size == 1 }.rows.map { it.conversation.id })

        // Imported again (or restored from a backup): the same id.
        g.database.conversationDao.upsert(row)
        g.conversations.appendUserMessage(a, "from the archive")
        runCurrent()

        assertEquals(setOf(a, kept), f.vm.ready { it.rows.size == 2 }.rows.map { it.conversation.id }.toSet(), "shown again")
        assertEquals(listOf(a), f.vm.stageDelete(listOf(a)), "and it can be deleted again")
        assertEquals(1, f.vm.commitDelete(listOf(a)).also { advanceUntilIdle() }.await())
        assertNull(g.conversations.get(a))
    }

    @Test
    fun `a deleted chat stays hidden while the list hasn't caught up`() = runTest {
        val f = fixture()
        val a = f.graph.chat("A", "one")
        f.vm.ready { it.rows.size == 1 }
        runCurrent()
        f.vm.stageDelete(listOf(a))
        val done = f.vm.commitDelete(listOf(a))
        // Each row the list shows in between, as the delete runs and the list catches up.
        val shown = mutableListOf<List<String>>()
        backgroundScope.launch { f.vm.uiState.collect { s -> (s as? ConversationsUiState.Ready)?.let { r -> shown += r.rows.map { it.conversation.id } } } }
        advanceUntilIdle()

        assertEquals(1, done.await())
        assertTrue(shown.isNotEmpty() && shown.none { a in it }, "never shown again: $shown")
    }

    // ---- #677: an agent chat's texts shortened for storage

    /** An agent chat whose reply [said] was shortened for storage, its full text in [full]'s file (none when null). */
    private suspend fun TestGraph.shortenedAgentChat(said: String, full: String?): String {
        val id = externalAgents.create("claude-acp", projectId = null, hostId = null)
        conversations.rename(id, "Long session")
        val reply = ExternalItem.Agent("a1", said, shortened = ExternalShortened("a1.txt"))
        val transcript = ExternalTranscript(listOf(ExternalItem.User("u0", "Explain the build", 1), reply), next = 2)
        database.externalAgentChatDao.setTranscript(id, transcript.encode(), 5)
        if (full != null) java.io.File(root, "agent-full-texts/$id").apply { mkdirs() }.resolve("a1.txt").writeText(full)
        return id
    }

    @Test
    fun `an export of an agent chat gives a shortened reply its full text back`() = runTest {
        val f = fixture()
        val full = "START " + "the whole explanation ".repeat(50) + "END"
        val id = f.graph.shortenedAgentChat("START" + ExternalShortened.MARKER + "END", full)
        f.vm.ready { it.rows.size == 1 }

        val chat = f.vm.exportChats(listOf(id), NOT_KEPT).single()

        val reply = chat.items.filterIsInstance<ChatItem.Assistant>().single().text
        assertEquals(full, reply)
        assertTrue(chat.items.none { (it as? ChatItem.Assistant)?.text?.contains("[…]") == true }, "no cut left")
        assertTrue(NOT_KEPT !in reply)
    }

    @Test
    fun `an export of an agent chat whose full text is gone keeps the shortened reply and says so`() = runTest {
        val f = fixture()
        val id = f.graph.shortenedAgentChat("START" + ExternalShortened.MARKER + "END", full = null)
        f.vm.ready { it.rows.size == 1 }

        val chat = f.vm.exportChats(listOf(id), NOT_KEPT).single()

        val reply = chat.items.filterIsInstance<ChatItem.Assistant>().single().text
        assertEquals("START" + ExternalShortened.MARKER + "END\n\n" + NOT_KEPT, reply)
        assertEquals("Explain the build", chat.items.filterIsInstance<ChatItem.User>().single().text, "whole items are as they were")
    }
}
