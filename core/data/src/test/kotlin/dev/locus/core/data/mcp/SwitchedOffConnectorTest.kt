package dev.locus.core.data.mcp

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ChatMode
import dev.locus.core.model.ProjectPolicy
import dev.locus.core.model.Role
import dev.locus.core.model.ToolGroup
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A call to a connector the chat or its project doesn't use is refused from Locus's own settings; the connector isn't asked. */
class SwitchedOffConnectorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val g = TestGraph(
        scope,
        AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false),
    )
    private val fake = FakeStdioServer().apply { extraTools = listOf("search") }

    @After
    fun cleanup() {
        scope.cancel()
        FakeStdioServer.stopAll()
    }

    /** The result of the model's call to the connector's search in a chat of [project] with [off] switched off. */
    private suspend fun resultOfCall(off: Set<String>, project: String? = null): String {
        g.stdioLauncher = fake
        g.library.addLocalMcpServer("Files", "npx -y server", emptyList(), emptyList())
        g.script(
            ScriptedProvider.toolCall("c1", "mcp_call", """{"connector":"files","tool":"search","arguments":{"text":"5"}}"""),
            ScriptedProvider.text("Done."),
        )
        val chat = g.conversations.create(ScriptedProvider.config.id, project).id
        g.conversations.setDisabledTools(chat, off)
        g.runner.send(chat, "search my files")
        withTimeout(30_000) { while (g.conversations.history(chat).lastOrNull()?.text != "Done.") kotlinx.coroutines.delay(20) }
        withTimeout(30_000) { g.runner.states.first { it[chat]?.running != true } }
        return g.conversations.history(chat).first { it.role == Role.TOOL }.toolResults.single().content
    }

    @Test
    fun `a connector switched off for the chat isn't contacted by a call`() = runBlocking<Unit> {
        val result = resultOfCall(off = setOf(ToolGroup.connectorKey("files")))
        assertTrue("switched off the connector" in result, result)
        assertEquals(0, fake.launches.size)
    }

    @Test
    fun `a connector outside the project isn't contacted by a call, in a read-only chat either`() = runBlocking<Unit> {
        val project = assertNotNull(g.projects.create("Garden")).id
        g.settingsStore.updateData { it.copy(projectPolicies = mapOf(project to ProjectPolicy(allowedConnectors = emptySet()))) }
        val result = resultOfCall(off = ChatMode.withMode(emptySet(), ChatMode.READ_ONLY), project = project)
        assertTrue("isn't enabled for this project" in result, result)
        assertEquals(0, fake.launches.size)
    }
}
