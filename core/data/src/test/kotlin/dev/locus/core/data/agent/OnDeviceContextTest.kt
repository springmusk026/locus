package dev.locus.core.data.agent

import dev.locus.core.agent.Compaction
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TokenUsage
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** #586: an on-device chat recovers from a full context, and its prompt is sized for the model it runs. */
class OnDeviceContextTest {
    private val phone = ScriptedProvider.config.copy(
        id = "phone", name = "On this phone", format = ApiFormat.ON_DEVICE, baseUrl = "", model = "gemma", contextWindow = 16_384, requiresKey = false,
    )
    private val settings = AppSettings(providers = listOf(phone, ScriptedProvider.config), defaultProviderId = "phone")

    @Test
    fun `an on-device chat summarises only when a request overflows, never at a threshold`() {
        val setup = assertNotNull(compactionSetup(phone, settings), "an overflow is summarised and sent again, as llamacpp.md says")
        assertFalse(setup.background, "one engine: no summary beside the run")
        assertFalse(Compaction.due(TokenUsage(input = 16_000, output = 300), setup))
        assertFalse(Compaction.due(TokenUsage(input = 1_000_000, output = 300), setup))
        // The window is the chat model's, so the summary keeps a share of the user's words that fits a small one.
        assertEquals(4_096, compactionSetup(phone, settings, modelWindow = 4_096).contextWindow)
        assertEquals(512, Compaction.keptTokens(4_096))
    }

    @Test
    fun `a chat on a small imported model gets a prompt sized for that model, not the provider's default`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        // A long USER.md: what a small window's prompt budget cuts.
        g.home.writePersona(dev.locus.core.agent.home.AgentHome.PersonaFile.USER, (1..120).joinToString("\n") { "- Fact number $it about the user, kept for the prompt." })
        // The default model's window is unknown to the rule: the provider's saved 16K is used.
        g.chatWindowRule = dev.locus.core.data.repository.ChatWindowRule { _, model -> if (model == "gguf:tiny") 4_096 else null }
        val default = g.conversations.get(g.conversations.create("phone").id)!!.systemPrompt
        val chat = g.conversations.create("phone").id
        // Settings → Models → "New chat" on a model: made on the provider, then switched before anything is sent.
        g.conversations.setModel(chat, "phone", "gguf:tiny")
        val small = g.conversations.get(chat)!!.systemPrompt
        assertTrue(small.length < default.length, "a 4K model's prompt is the compact one (${small.length} vs ${default.length})")
        // Back on the default model, the prompt is the default's again.
        g.conversations.setModel(chat, "phone", null)
        assertEquals(default.length, g.conversations.get(chat)!!.systemPrompt.length)
    }

    @Test
    fun `a cloud chat's prompt isn't rebuilt when its model changes`() = runTest {
        val cloud = ScriptedProvider.config
        val g = TestGraph(backgroundScope, settings.copy(defaultProviderId = cloud.id))
        val chat = g.conversations.create(cloud.id).id
        val before = g.conversations.get(chat)!!.systemPrompt
        g.conversations.setModel(chat, cloud.id, "other-model")
        assertEquals(before, g.conversations.get(chat)!!.systemPrompt)
    }
}
