package dev.locus.core.data.agent

import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.repository.ModelChatWindowRule
import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.PlatformContextWindow
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A new chat's prompt on Bedrock, Vertex or Azure OpenAI (any provider since #717) is sized for the window of the model it starts on, by the
 * rule the meter, compaction and summaries use ([PlatformContextWindow.forModel]).
 */
class CloudPromptWindowTest {
    private val phone = ScriptedProvider.config.copy(
        id = "phone", name = "On this phone", format = ApiFormat.ON_DEVICE, baseUrl = "", model = "gemma", contextWindow = 16_384, requiresKey = false,
    )

    /** A Bedrock provider whose saved window (a small one, say a gateway's) is for its default model only. */
    private val bedrock = ProviderConfig(
        "br", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "anthropic.claude-opus-5-5", contextWindow = 16_000,
    )

    /** The same platform with no saved window, started on Haiku: the prompt a 200,000-token window gets. */
    private val reference = bedrock.copy(id = "ref", model = HAIKU, contextWindow = null)

    private val settings = AppSettings(providers = listOf(phone, bedrock, reference, ScriptedProvider.config), defaultProviderId = "phone")

    @Test
    fun `the window rule gives a cloud platform's model its own window, and the saved one only to the default`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val rule = ModelChatWindowRule(g.settingsRepository, g.directory)
        assertEquals(200_000, rule.contextWindow("br", HAIKU))
        assertEquals(16_000, rule.contextWindow("br", null))
        assertEquals(200_000, rule.contextWindow("ref", null))
        // Other cloud providers: their saved window on the default model. The rule gives it now (#717); before, it gave
        // none and the prompt fell back to the same saved 100,000.
        assertEquals(100_000, rule.contextWindow(ScriptedProvider.config.id, null))
    }

    @Test
    fun `a chat switched to another Bedrock model before its first message gets a prompt for that model's window`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        // A long USER.md: what a small window's prompt budget cuts.
        g.home.writePersona(AgentHome.PersonaFile.USER, (1..120).joinToString("\n") { "- Fact number $it about the user, kept for the prompt." })
        val expected = g.conversations.get(g.conversations.create("ref").id)!!.systemPrompt
        // Started on the provider's default, whose saved 16,000-token window gets the compact prompt.
        val chat = g.conversations.create("br").id
        val small = g.conversations.get(chat)!!.systemPrompt
        assertTrue(small.length < expected.length, "the saved small window's prompt is the compact one")
        // Switched to Haiku on the same provider before anything is sent: Haiku's 200,000-token window, as the meter uses.
        g.conversations.setModel(chat, "br", HAIKU)
        assertEquals(expected.length, g.conversations.get(chat)!!.systemPrompt.length)
        // Back on the default, the compact prompt again.
        g.conversations.setModel(chat, "br", null)
        assertEquals(small.length, g.conversations.get(chat)!!.systemPrompt.length)
    }

    private companion object {
        const val HAIKU = "global.anthropic.claude-haiku-4-5"
    }
}
