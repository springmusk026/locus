package dev.locus.feature.chat

import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.Steps
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A staged delete outlives the chat list's view model (#712): Back on the chat list finishes the activity and clears
 * the model while the process lives, and the next chat list shares the same window ([StagedChatDeletes]). With virtual
 * time over TestGraph, as [BulkChatsTest].
 */
class StagedChatDeletesTest {
    @get:Rule
    val main = MainDispatcherRule()

    /** The first chat list's model, cleared as Back finishes the activity; the next one's. */
    private val first = ViewModelHost()
    private val next = ViewModelHost()

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            first.clear()
            next.clear()
        }
    }

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    /** The process: its database and the one [StagedChatDeletes], on the application scope. */
    private class Process(val graph: TestGraph, val staged: StagedChatDeletes)

    private fun TestScope.process(): Process {
        // With Steps, which stop nothing here, the queue's files go on the test's own time: a delete ends with them.
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler), steps = Steps())
        val drafts = ChatDrafts(dir = null)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val deleter = ChatDeleter(g.conversations, g.runner, g.browser, drafts, g.externalAgents, lock, io = g.io)
        return Process(g, StagedChatDeletes(backgroundScope, g.conversations, g.runner, deleter, drafts, g.externalAgents))
    }

    /** A chat list's model on [host], showing its list. */
    private fun TestScope.chatList(p: Process, host: ViewModelHost): ConversationsViewModel {
        val g = p.graph
        val vm = host.add(
            ConversationsViewModel(
                g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository,
                browser = g.browser, external = g.externalAgents, appScope = backgroundScope, stagedDeletes = p.staged,
            ),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return vm
    }

    private suspend fun ConversationsViewModel.rows(until: (List<String>) -> Boolean = { true }): List<String> =
        uiState.first { it is ConversationsUiState.Ready && until(it.rows.map { r -> r.conversation.id }) }
            .let { (it as ConversationsUiState.Ready).rows.map { r -> r.conversation.id } }

    private suspend fun TestGraph.chat(title: String, text: String): String {
        val id = conversations.create(ScriptedProvider.config.id).id
        conversations.appendUserMessage(id, text)
        conversations.rename(id, title)
        return id
    }

    /** Two chats, [x] staged for delete from the first chat list, which then goes as Back finishes the activity. */
    private suspend fun TestScope.stagedThenBack(p: Process): Pair<String, String> {
        val x = p.graph.chat("X", "one")
        val y = p.graph.chat("Y", "two")
        val vm = chatList(p, first)
        vm.rows { it.size == 2 }
        runCurrent()
        assertEquals(listOf(x), vm.stageDelete(listOf(x), host = Any()))
        first.clear()
        return x to y
    }

    @Test
    fun `a chat staged before the chat list was cleared stays hidden in the next one, which offers its Undo again`() = runTest {
        val p = process()
        val (x, y) = stagedThenBack(p)
        advanceTimeBy(10_000)

        val vm = chatList(p, next)
        assertEquals(listOf(y), vm.rows { y in it })
        val offered = vm.unofferedDeletes(host = Any())
        assertEquals(listOf(listOf(x)), offered)

        assertEquals(setOf(x), vm.undoDelete(offered.single()))
        assertEquals(setOf(x, y), vm.rows { it.size == 2 }.toSet())
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS * 2)
        runCurrent()
        assertNotNull(p.graph.conversations.get(x))
    }

    @Test
    fun `the old window never deletes a chat the next chat list shows`() = runTest {
        val p = process()
        val (x, _) = stagedThenBack(p)
        advanceTimeBy(30_000)

        val vm = chatList(p, next)
        // Brought back from the next chat list: the window that began in the cleared one is over.
        assertEquals(setOf(x), vm.undoDelete(listOf(x)))
        assertTrue(x in vm.rows { x in it })
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS)
        runCurrent()

        assertNotNull(p.graph.conversations.get(x))
        assertTrue(x in vm.rows())
    }

    @Test
    fun `deleting again right after an undo isn't cut short by the old window`() = runTest {
        val p = process()
        val (x, _) = stagedThenBack(p)
        advanceTimeBy(30_000)

        val vm = chatList(p, next)
        vm.undoDelete(listOf(x))
        vm.rows { x in it }
        runCurrent()
        val again = vm.stageDelete(listOf(x), host = Any())
        assertEquals(listOf(x), again)
        // Past the end of the first window, well inside the new one.
        advanceTimeBy(31_000)
        runCurrent()

        assertEquals(setOf(x), vm.undoDelete(again), "not \"Already deleted\"")
        assertNotNull(p.graph.conversations.get(x))
    }

    @Test
    fun `an Undo offered again has a whole window, and a host that shows it already isn't offered it twice`() = runTest {
        val p = process()
        val (x, y) = stagedThenBack(p)
        advanceTimeBy(50_000)

        val vm = chatList(p, next)
        val host = Any()
        val offered = vm.unofferedDeletes(host)
        assertEquals(listOf(listOf(x)), offered)
        assertEquals(emptyList(), vm.unofferedDeletes(host), "back from a chat: its message is still up")
        // Past the end of the first window: the message offered now still undoes it.
        advanceTimeBy(20_000)
        runCurrent()
        assertNotNull(p.graph.conversations.get(x))
        assertEquals(listOf(y), vm.rows())
        assertEquals(setOf(x), vm.undoDelete(offered.single()))
    }

    @Test
    fun `with no chat list left, the window commits, and the next chat list neither lists the chat nor offers its Undo`() = runTest {
        val p = process()
        val (x, y) = stagedThenBack(p)
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS + 1_000)
        runCurrent()
        // The delete runs on the application scope, partly on real threads: wait for the list to lose the chat.
        p.graph.conversations.listed.first { list -> list.none { it.id == x } }
        assertNull(p.graph.conversations.get(x))

        val vm = chatList(p, next)
        assertEquals(listOf(y), vm.rows())
        assertEquals(emptyList(), vm.unofferedDeletes(host = Any()))
    }
}
