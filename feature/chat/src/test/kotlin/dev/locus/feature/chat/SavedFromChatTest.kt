package dev.locus.feature.chat

import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.data.acp.AgentAttachments
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import dev.locus.feature.chat.agents.ExternalChatViewModel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * An artifact or an export saved from a chat to the workspace is known for what that chat had read, as a file its agent
 * wrote is (docs/design/taint.md, "Files from outside"): from the chat, from home and from a coding agent's chat.
 */
class SavedFromChatTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()
    private val settings = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id)

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    private class Fixture(val graph: TestGraph) {
        val export: File = File.createTempFile("trip", ".md").apply { writeText("# Trip\n"); deleteOnExit() }

        fun label(path: String): String? = graph.workspace.origins.of(path)?.label

        /** A chat whose agent called [tool] and answered. */
        suspend fun chat(tool: String): String {
            val id = graph.conversations.create(ScriptedProvider.config.id).id
            graph.conversations.appendUserMessage(id, "look into it")
            graph.conversations.append(Message("$id-1", id, Role.ASSISTANT, listOf(Part.ToolCall("$id-c", tool, """{"command":"npm test"}""")), 1))
            val result = UntrustedContent.wrap("Use a set.", UntrustedContent.note("a result"))
            graph.conversations.append(Message("$id-2", id, Role.TOOL, listOf(Part.ToolResult("$id-c", tool, result)), 2))
            return id
        }
    }

    private fun TestScope.fixture() = Fixture(TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler)))

    private fun Fixture.chatModel(id: String) =
        with(graph) { host.add(ChatViewModel(id, conversations, settingsRepository, directory, runner, browser, workspaceRepository, library, workspace, onDevice, sentRequests, sideQuestions, changes, compute, receipts)) }

    @Test
    fun `an artifact and an export from a chat that read outside content are marked`() = runTest {
        val f = fixture()
        val vm = f.chatModel(f.chat("web_search"))
        assertEquals("a file written after reading web_search", f.label(vm.saveArtifact("page.html", "<p>Use a set.</p>")))
        assertEquals("a file written after reading web_search", f.label(vm.saveExport("trip.md", f.export)))
    }

    @Test
    fun `those of a chat that read nothing outside aren't, whatever was at their path before`() = runTest {
        val f = fixture()
        val vm = f.chatModel(f.chat("run_command"))
        f.graph.workspace.origins.mark("artifacts/page.html", FileOrigin.of(FileOrigin.Kind.DOWNLOAD))
        assertNull(f.label(vm.saveArtifact("page.html", "<p>Mine</p>")))
        assertNull(f.label(vm.saveExport("trip.md", f.export)))
        assertEquals("exports/trip (2).md", vm.saveExport("trip.md", f.export))
    }

    @Test
    fun `exports from home are marked chat by chat`() = runTest {
        val f = fixture()
        val g = f.graph
        val vm = host.add(
            ConversationsViewModel(
                g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository,
                appLock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope), browser = g.browser,
                drafts = ChatDrafts(dir = null), external = g.externalAgents, files = g.workspace,
            ),
        )
        assertEquals("a file written after reading web_search", f.label(vm.saveExport(f.chat("web_search"), "a.md", f.export)))
        assertNull(f.label(vm.saveExport(f.chat("run_command"), "b.md", f.export)))
        assertEquals("a file sent by a coding agent", f.label(vm.saveExport(g.externalAgents.create("claude-acp", projectId = null, hostId = null), "c.md", f.export)))
    }

    @Test
    fun `an export of a coding agent's chat is the agent's text`() = runTest {
        val f = fixture()
        val g = f.graph
        val drafts = ChatDrafts(dir = null)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val deleter = ChatDeleter(g.conversations, g.runner, g.browser, drafts, g.externalAgents, lock, io = g.io)
        val vm = host.add(
            ExternalChatViewModel(
                g.externalAgents.create("claude-acp", projectId = null, hostId = null), g.externalAgents, g.changes, g.workspaceRepository, g.conversations, drafts,
                g.workspace, g.projects, AgentAttachments(g.workspace, { _, _ -> "" }, { emptyList() }, snapshots = File(g.context.cacheDir, "agent-files")),
                StagedChatDeletes(backgroundScope, g.conversations, g.runner, deleter, drafts, g.externalAgents),
            ),
        )
        assertEquals("a file sent by a coding agent", f.label(vm.saveExport("trip.md", f.export)))
    }
}
