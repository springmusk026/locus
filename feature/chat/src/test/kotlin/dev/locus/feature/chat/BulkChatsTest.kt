package dev.locus.feature.chat

import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, val drafts: ChatDrafts, val lock: AppLock, val cleared: MutableList<String>, val vm: ConversationsViewModel)

    private fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val drafts = ChatDrafts(dir = null)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val cleared = mutableListOf<String>()
        val vm = host.add(
            ConversationsViewModel(
                g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository,
                appLock = lock, browser = g.browser, drafts = drafts, external = g.externalAgents,
                notices = { ids -> cleared += ids },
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

        val chats = f.vm.exportChats(listOf(own, agent, diary, "gone"))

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
        assertEquals(listOf("My diary"), f.vm.exportChats(listOf(diary)).map { it.title }, "once unlocked it can be exported")
    }
}
