package dev.locus.feature.chat

import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Conversation
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Picking a coding agent in a chat and on home (docs/design/unified-agent-chats.md, "Picking an agent"): an empty chat
 * becomes the agent's with the box's text as its draft; a chat with messages opens a new agent chat in its project
 * with that text; a temporary chat stays as it is; home's next message starts the agent's chat.
 */
class AgentPickFlowTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val tmp = TemporaryFolder()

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

    private fun TestScope.graph() = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))

    private fun TestScope.chatScreen(g: TestGraph, chat: String, drafts: ChatDrafts): ChatViewModel {
        val vm = host.add(
            ChatViewModel(
                chat, g.conversations, g.settingsRepository, g.directory, g.runner, g.browser, g.workspaceRepository, g.library,
                g.workspace, g.onDevice, g.sentRequests, g.sideQuestions, g.changes, g.compute, g.receipts,
                projectRepository = g.projects, drafts = drafts, external = g.externalAgents,
            ),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return vm
    }

    private class Opened {
        val chats = mutableListOf<Pair<String, String?>>()
        var moved = 0
    }

    private fun ChatViewModel.pick(agentId: String, draft: String, opened: Opened) =
        pickAgent(agentId, place = dev.locus.core.data.acp.AgentPlace.PHONE, draft = draft, onOpenChat = { id, d -> opened.chats += id to d }, onMoved = { opened.moved++ })

    @Test
    fun `an empty chat becomes the agent's in place, keeping what was typed`() = runTest {
        val g = graph()
        val drafts = ChatDrafts(File(tmp.root, "drafts"))
        val chat = g.conversations.create(settings.defaultProviderId).id
        val vm = chatScreen(g, chat, drafts)
        val opened = Opened()

        vm.pick("codex-acp", "fix the build", opened)
        runCurrent()

        assertEquals(Conversation.EXTERNAL_AGENT, g.conversations.get(chat)?.agentType)
        assertEquals("codex-acp", g.database.externalAgentChatDao.get(chat)?.agentId)
        assertEquals("fix the build", drafts.get(chat))
        // In place: the gate shows the agent chat; nothing else opens.
        assertTrue(opened.chats.isEmpty())
        assertEquals(0, opened.moved)
        assertFalse(vm.agentPicker.value?.adopting == true)
    }

    @Test
    fun `a chat with messages opens a new agent chat in its project, with the draft`() = runTest {
        val g = graph()
        val project = assertNotNull(g.projects.create("Garden"))
        val chat = g.conversations.create(settings.defaultProviderId, projectId = project.id).id
        g.conversations.appendUserMessage(chat, "hello")
        val vm = chatScreen(g, chat, ChatDrafts(File(tmp.root, "drafts")))
        val opened = Opened()

        vm.pick("claude-acp", "now in Claude", opened)
        runCurrent()

        assertNull(g.conversations.get(chat)?.agentType)
        val (id, draft) = opened.chats.single()
        assertEquals("now in Claude", draft)
        assertEquals(1, opened.moved)
        val made = assertNotNull(g.conversations.get(id))
        assertEquals(Conversation.EXTERNAL_AGENT, made.agentType)
        assertEquals(project.id, made.projectId)
        assertEquals("claude-acp", g.database.externalAgentChatDao.get(id)?.agentId)
    }

    @Test
    fun `a temporary chat stays as it is`() = runTest {
        val g = graph()
        val chat = g.conversations.create(settings.defaultProviderId, temporary = true).id
        val vm = chatScreen(g, chat, ChatDrafts(File(tmp.root, "drafts")))
        val opened = Opened()

        vm.pick("codex-acp", "hi", opened)
        runCurrent()

        assertNull(g.conversations.get(chat)?.agentType)
        assertNull(g.database.externalAgentChatDao.get(chat))
        assertTrue(opened.chats.isEmpty())
    }

    @Test
    fun `home starts the agent on the machine picked, and the next time that's its place without asking`() = runTest {
        val g = graph()
        g.settingsRepository.saveSshHost(dev.locus.core.model.SshHost("h1", "mac-mini", "10.0.0.2", user = "sam", fingerprint = "SHA256:x"), password = null, privateKey = null, passphrase = null)
        val vm = host.add(
            ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, external = g.externalAgents),
        )
        backgroundScope.launch { vm.composer.collect {} }
        runCurrent()
        val place = dev.locus.core.data.acp.AgentPlace("h1", "/Users/sam/app")

        vm.setAgent("codex-acp", place)
        runCurrent()
        assertEquals(place, vm.composer.value.settings.agents?.chosenPlace)
        vm.start("Fix the flaky test") { }
        runCurrent()

        val row = g.externalAgents.chats.first().single()
        assertEquals("h1" to "/Users/sam/app", row.hostId to row.cwd)
        assertNull(row.projectId)
        val agents = assertNotNull(vm.composer.value.settings.agents)
        assertEquals(AgentStep.Start(place), agentStep(agents.agents.first { it.spec.id == "codex-acp" }, agents, explained = true))
    }

    @Test
    fun `home's message for a machine removed meanwhile is kept unsent`() = runTest {
        val g = graph()
        val drafts = ChatDrafts(File(tmp.root, "drafts"))
        val vm = host.add(
            ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, drafts = drafts, external = g.externalAgents),
        )
        vm.setAgent("codex-acp", dev.locus.core.data.acp.AgentPlace("gone", "/srv/app"))
        var opened: String? = null
        vm.start("Fix the flaky test") { opened = it }
        runCurrent()
        assertEquals("Fix the flaky test", drafts.get(assertNotNull(opened)))
        assertTrue(g.externalAgents.chats.first().isEmpty())
    }

    @Test
    fun `home picks an agent for the next chat, and a temporary chat clears it`() = runTest {
        val g = graph()
        val vm = host.add(
            ConversationsViewModel(g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository, external = g.externalAgents),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        backgroundScope.launch { vm.composer.collect {} }
        runCurrent()
        fun chosen(): String? {
            runCurrent()
            return vm.composer.value.settings.agents?.chosen
        }

        vm.setAgent("codex-acp")
        assertEquals("codex-acp", chosen())
        assertTrue(vm.composer.value.settings.agents!!.home)
        vm.setTemporary(true)
        assertNull(chosen())
        // Not while temporary.
        vm.setAgent("codex-acp")
        assertNull(chosen())
        vm.setTemporary(false)
        vm.setAgent("codex-acp")

        var created: String? = null
        vm.start("Fix the flaky test") { created = it }
        runCurrent()

        val id = assertNotNull(created)
        val chat = assertNotNull(g.conversations.get(id))
        assertEquals(Conversation.EXTERNAL_AGENT, chat.agentType)
        assertEquals("Fix the flaky test", chat.title)
        assertEquals("codex-acp", g.database.externalAgentChatDao.get(id)?.agentId)
    }
}
