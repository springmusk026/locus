package dev.locus.core.data.integrations

import android.app.Application
import dev.locus.core.agent.integrations.DisclosureLines
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.model.AiDisclosure
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The line on what the agent writes to other people, in the app's language, and that the app's tools use it (docs/design/ai-marks.md). */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class DisclosureTextTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun `only email names the user, and only when a name is set`() {
        assertEquals(DisclosureLines.ENGLISH, disclosureLines(context.resources, AiDisclosure()))
        assertEquals(DisclosureLines.ENGLISH.copy(email = "Sent by an AI agent for Ana 100% Ruiz"), disclosureLines(context.resources, AiDisclosure(name = " Ana 100%\nRuiz ")))
        assertNull(disclosureLines(context.resources, AiDisclosure(enabled = false, name = "Ana")))
    }

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "es")
    fun `the lines are in the app's language`() {
        assertEquals("Enviado por un agente de IA en nombre de Ana", disclosureLines(context.resources, AiDisclosure(name = "Ana"))!!.email)
    }

    @Test
    fun `the app's email and GitHub tools follow the setting at each call`() = runTest {
        val graph = TestGraph(backgroundScope)
        val tools = ToolCatalog.allTools(
            workspace = graph.workspace, http = graph.httpClient, browser = graph.browser, linux = graph.linux, home = graph.home,
            secrets = { null }, mcp = graph.mcp, ssh = graph.ssh, settings = graph.settingsRepository, context = context, scripts = dev.locus.core.data.script.SandboxScriptEngine(context),
            conversations = graph.conversations, asker = dev.locus.core.agent.tools.QuestionDesk(), subagents = { error("not started") },
        ).associateBy { it.spec.name }
        suspend fun shown(tool: String) = tools.getValue(tool).preview(JsonObject(mapOf("to" to JsonPrimitive("bo@example.com"), "body" to JsonPrimitive("Hi"))))!!.rows.last().value
        assertEquals("Sent by an AI agent\n\nHi", shown("email_send"))
        graph.settingsRepository.setAiDisclosure(AiDisclosure(name = "Ana"))
        assertEquals("Sent by an AI agent for Ana\n\nHi", shown("email_send"))
        assertEquals("_Posted by an AI agent on behalf of this account's owner_\n\nHi", shown("github_comment"))
        graph.settingsRepository.setAiDisclosure(AiDisclosure(enabled = false))
        assertEquals(listOf("Hi", "Hi"), listOf(shown("email_send"), shown("github_comment")))
    }
}
