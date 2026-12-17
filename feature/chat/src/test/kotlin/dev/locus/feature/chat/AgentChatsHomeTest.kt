package dev.locus.feature.chat

import dev.locus.core.data.acp.ExternalActivity
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Conversation
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Coding agents' chats on home, in search and on project pages (docs/design/unified-agent-chats.md): listed with
 * their agent's logo and name once the user wrote in them, found by what was said, deleted through ExternalAgents;
 * and the chat route's gate, which opens them.
 */
class AgentChatsHomeTest {
    @get:Rule val main = MainDispatcherRule()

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

    private class Fixture(val graph: TestGraph, val vm: ConversationsViewModel)

    private fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val vm = host.add(
            ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, external = g.externalAgents),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return Fixture(g, vm)
    }

    private suspend fun ConversationsViewModel.ready(until: (ConversationsUiState.Ready) -> Boolean = { true }) =
        uiState.first { it is ConversationsUiState.Ready && until(it) } as ConversationsUiState.Ready

    private suspend fun TestGraph.agentChat(title: String, said: String? = null, projectId: String? = null): String {
        val id = externalAgents.create("claude-acp", projectId = projectId, hostId = null)
        conversations.rename(id, title)
        if (said != null) {
            val transcript = ExternalTranscript(listOf(ExternalItem.User("u0", said, 1), ExternalItem.Agent("a1", "Done.")), next = 2)
            database.externalAgentChatDao.setTranscript(id, transcript.encode(), 5)
        }
        return id
    }

    @Test
    fun `an agent chat is on home with its agent once the user wrote in it`() = runTest {
        val f = fixture()
        val own = f.graph.conversations.create(ScriptedProvider.config.id).id
        f.graph.conversations.appendUserMessage(own, "hello")
        val agent = f.graph.agentChat("Fix the build")
        // Never written in: hidden, as an empty Locus chat is.
        assertEquals(listOf(own), f.vm.ready { it.rows.isNotEmpty() }.rows.map { it.conversation.id })

        f.graph.database.externalAgentChatDao.setTranscript(agent, ExternalTranscript().user("Fix the flaky gradle cache", 1).encode(), 99)
        val row = f.vm.ready { r -> r.rows.any { it.conversation.id == agent } }.rows.single { it.conversation.id == agent }
        assertEquals(RowAgent("claude-acp", "Claude"), row.agent)
        assertEquals("", row.providerName)
        assertNull(f.vm.ready().rows.single { it.conversation.id == own }.agent)
    }

    @Test
    fun `search finds an agent chat by what was said, and pin and rename work on it`() = runTest {
        val f = fixture()
        val agent = f.graph.agentChat("Build fix", said = "the gradle daemon died")
        f.vm.search("daemon")
        val found = f.vm.ready { it.query == "daemon" && !it.searchPending }
        assertEquals(listOf(agent), found.rows.map { it.conversation.id })
        // With the matching words, which open the chat at that message.
        assertEquals("u0", found.hits.getValue(agent).message?.id)
        assertEquals("the gradle daemon died", found.hits.getValue(agent).message?.snippet?.text)
        f.vm.search(null)

        f.vm.setPinned(agent, true)
        f.vm.rename(agent, "Gradle daemon")
        val row = f.vm.ready { r -> r.rows.any { it.conversation.id == agent && it.conversation.pinned && it.conversation.title == "Gradle daemon" } }
        assertNotNull(row.rows.single().agent)
    }

    @Test
    fun `deleting an agent chat goes through ExternalAgents and takes its rows`() = runTest {
        val f = fixture()
        val agent = f.graph.agentChat("Build fix", said = "the gradle daemon died")
        f.vm.ready { it.rows.isNotEmpty() }
        f.vm.delete(agent)
        f.vm.ready { it.rows.isEmpty() }
        assertNull(f.graph.conversations.get(agent))
        assertNull(f.graph.database.externalAgentChatDao.get(agent))
    }

    @Test
    fun `a project's page lists its agent chats with their agent`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val project = assertNotNull(g.projects.create("Garden"))
        val agent = g.agentChat("Planter app", said = "add a watering log", projectId = project.id)
        g.agentChat("Never used", projectId = project.id)
        val vm = host.add(ProjectsViewModel(g.projects, g.conversations, g.settingsRepository))
        val chats = vm.chats(project.id)
        backgroundScope.launch { chats.collect {} }
        backgroundScope.launch { vm.agents.collect {} }
        backgroundScope.launch { vm.rows.collect {} }
        runCurrent()
        assertEquals(listOf(agent), chats.first { it.isNotEmpty() }.map { it.id })
        assertEquals("Claude", vm.agents.first { it.isNotEmpty() }.getValue(agent).name)
        assertEquals(1, vm.rows.first { it != null }!!.single().chats)
    }

    @Test
    fun `an agent working or asking shows on its row like a run`() = runTest {
        val own = mapOf("locus" to RowRun(running = true, approval = false, interrupted = false))
        val agents = mapOf("asks" to ExternalActivity(working = true, asking = true), "works" to ExternalActivity(working = true, asking = false))
        val runs = withAgentRuns(flowOf(own), flowOf(agents)).first()
        assertEquals(RowRun(running = true, approval = true, interrupted = false), runs["asks"])
        assertEquals(RowRun(running = true, approval = false, interrupted = false), runs["works"])
        assertEquals(own["locus"], runs["locus"])
    }

    @Test
    fun `the gate opens an agent chat as the agent's and a missing one as gone`() {
        val locus = Conversation("a", "Chat", null, "s", 0, 0)
        val agent = locus.copy(hidden = true, agentType = Conversation.EXTERNAL_AGENT)
        assertEquals(ChatKind.LOCUS, nextChatKind(ChatKind.LOADING, locus))
        assertEquals(ChatKind.AGENT, nextChatKind(ChatKind.LOADING, agent))
        assertEquals(ChatKind.MISSING, nextChatKind(ChatKind.LOADING, null))
        // Deleted while open: the screen shown stays (it says the chat is gone and goes back itself).
        assertEquals(ChatKind.AGENT, nextChatKind(ChatKind.AGENT, null))
        assertEquals(ChatKind.LOCUS, nextChatKind(ChatKind.LOCUS, null))
        assertTrue(nextChatKind(ChatKind.MISSING, agent) == ChatKind.AGENT)
    }
}
