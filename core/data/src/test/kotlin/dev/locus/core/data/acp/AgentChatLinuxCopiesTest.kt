package dev.locus.core.data.acp

import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The copies of Linux files Locus made for an agent chat go with the chat (docs/design/external-agents.md). */
class AgentChatLinuxCopiesTest {
    private val agent = CustomAgent("fake-agent", "Fake", "fake-acp")

    /** A copy as [AgentFileResolver] makes one: `inbox/agents/<chat>/linux/<hash>/<name>`. */
    private fun TestGraph.copy(chatId: String): File =
        File(workspace.base, "${WorkspaceMediaSink.linuxCopies(chatId)}/1a2b3c/p.jpg").apply { parentFile?.mkdirs(); writeText("jpeg") }

    @Test
    fun `deleting a chat removes its Linux copies and leaves other chats' copies`() = runTest {
        val g = TestGraph(backgroundScope, AppSettings(customAgents = listOf(agent)))
        g.externalAgents.launcher = ExternalLauncher { _, _, scope: CoroutineScope -> FakeAcpAgent(scope) }
        val gone = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val kept = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        val goneCopy = g.copy(gone)
        val keptCopy = g.copy(kept)
        // What the agent sent is saved next to the copies, and isn't one of them.
        val sent = File(g.workspace.base, "${WorkspaceMediaSink.chatFolder(gone)}/chart.png").apply { writeText("png") }

        g.externalAgents.delete(gone)

        assertFalse(File(g.workspace.base, WorkspaceMediaSink.linuxCopies(gone)).exists(), "the chat's copies folder is gone")
        assertFalse(goneCopy.exists())
        assertTrue(keptCopy.isFile, "another chat's copy stays")
        assertTrue(sent.isFile, "a file the agent sent stays")
    }
}
