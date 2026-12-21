package dev.locus.core.data.agent

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * #671: chats on Claude in Bedrock or Vertex, and on Azure OpenAI, have a context window to compact below even with
 * none saved, and a Bedrock id meets its Claude model's long-context price step.
 */
class CloudContextWindowTest {
    private val settings = AppSettings()
    private val bedrockUrl = AnthropicCloud.Bedrock("us-east-1").baseUrl
    private val vertexUrl = AnthropicCloud.Vertex("my-project", "global").baseUrl

    private fun claude(baseUrl: String, model: String) = ProviderConfig("c", "Claude", ApiFormat.ANTHROPIC_MESSAGES, baseUrl, model)

    /**
     * [compactionSetup] for [provider] saved as it is: a saved window counts for the model it was saved with, and only a
     * saved provider says which that is (#717).
     */
    private fun savedSetup(provider: ProviderConfig) = compactionSetup(provider, AppSettings(providers = listOf(provider)))

    private fun azure(deployment: String, window: Int? = null) =
        ProviderConfig("az", "Azure OpenAI", ApiFormat.OPENAI_CHAT, "https://my-res.openai.azure.com/openai/v1", deployment, contextWindow = window)

    @Test
    fun `Bedrock and Vertex chats with no saved window compact below the model's documented one`() {
        assertEquals(1_000_000, compactionSetup(claude(bedrockUrl, "anthropic.claude-opus-5-5"), settings).contextWindow)
        assertEquals(800_000, compactionSetup(claude(bedrockUrl, "anthropic.claude-opus-5-5"), settings).limit)
        assertEquals(1_000_000, compactionSetup(claude(bedrockUrl, "us.anthropic.claude-sonnet-5-5"), settings).contextWindow)
        assertEquals(200_000, compactionSetup(claude(bedrockUrl, "global.anthropic.claude-haiku-4-5"), settings).contextWindow)
        assertEquals(200_000, compactionSetup(claude(vertexUrl, "claude-haiku-4-5@20251001"), settings).contextWindow)
        assertEquals(1_000_000, compactionSetup(claude(vertexUrl, "claude-opus-4-6"), settings).contextWindow)
    }

    @Test
    fun `an unknown Claude id on a cloud host gets 200,000, and a saved window still wins`() {
        assertEquals(200_000, compactionSetup(claude(bedrockUrl, "anthropic.claude-next-9"), settings).contextWindow)
        assertEquals(200_000, compactionSetup(claude(vertexUrl, "claude-next-9"), settings).contextWindow)
        assertEquals(500_000, savedSetup(claude(bedrockUrl, "anthropic.claude-opus-5-5").copy(contextWindow = 500_000)).contextWindow)
    }

    @Test
    fun `an Azure deployment with no saved window gets the catalogue's figure for its name, else 128,000`() {
        assertEquals(128_000, compactionSetup(azure("prod-chat"), settings).contextWindow)
        assertEquals(102_400, compactionSetup(azure("prod-chat"), settings).limit)
        // The runner passes the window of the model it runs (chatModelWindow): a deployment named after its base model gets the catalogue's.
        assertEquals(400_000, compactionSetup(azure("gpt-5.6"), settings, modelWindow = 400_000).contextWindow)
        assertEquals(64_000, savedSetup(azure("prod-chat", window = 64_000)).contextWindow)
    }

    @Test
    fun `a Bedrock or Vertex Haiku 5_5 compacts below its long-context price step`() {
        assertEquals(90_000, compactionSetup(claude(bedrockUrl, "anthropic.claude-haiku-5-5"), settings).ceiling)
        assertEquals(90_000, compactionSetup(claude(bedrockUrl, "us.anthropic.claude-haiku-5-5"), settings).ceiling)
        assertEquals(90_000, compactionSetup(claude(vertexUrl, "claude-haiku-5-5"), settings).ceiling)
        assertEquals(90_000, compactionSetup(claude(bedrockUrl, "us.anthropic.claude-haiku-5-5"), settings).limit)
    }

    @Test
    fun `other providers keep what they had`() {
        // Anthropic's own API compacts on the server: no window or ceiling of Locus's own.
        val firstParty = compactionSetup(claude("https://api.anthropic.com", "claude-haiku-5-5"), settings)
        assertNull(firstParty.contextWindow)
        assertNull(firstParty.ceiling)
        // Any other host still has only its saved window.
        val other = ProviderConfig("o", "Other", ApiFormat.OPENAI_CHAT, "https://other.test/v1", "some-model")
        assertNull(compactionSetup(other, settings).contextWindow)
        assertEquals(32_000, savedSetup(other.copy(contextWindow = 32_000)).contextWindow)
    }
}

/**
 * #671: a chat that runs another model than its provider's default is measured against that model's window, by the
 * rule the chat's meter uses, everywhere: compaction, summaries and the failure card ([chatModelWindow]).
 */
class ChatModelWindowTest {
    private val bedrock = ProviderConfig(
        "b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "anthropic.claude-opus-5-5", contextWindow = 1_000_000,
    )
    private val azure = ProviderConfig("az", "Azure OpenAI", ApiFormat.OPENAI_CHAT, "https://my-res.openai.azure.com/openai/v1", "prod-chat", contextWindow = 64_000)
    private val foundry = ProviderConfig("f", "Foundry", ApiFormat.OPENAI_CHAT, "https://my-res.services.ai.azure.com/models", "mistral-large", contextWindow = 32_000)
    private val settings = AppSettings(providers = listOf(bedrock, azure, foundry))

    @Test
    fun `a Bedrock chat switched from a 1M Opus default to Haiku 4_5 compacts below 200,000`() = kotlinx.coroutines.test.runTest {
        val g = dev.locus.core.testing.TestGraph(backgroundScope, settings)
        // chatProvider keeps the saved window when it swaps the model in.
        val haiku = bedrock.copy(model = "anthropic.claude-haiku-4-5")
        assertEquals(200_000, g.directory.compactionWindow(haiku, settings))
        assertEquals(160_000, compactionSetup(haiku, settings, modelWindow = g.directory.compactionWindow(haiku, settings)).limit)
        assertEquals(200_000, g.directory.chatModelWindow(haiku, settings))
        // On the default model the saved window still counts.
        assertEquals(1_000_000, g.directory.compactionWindow(bedrock, settings))
    }

    @Test
    fun `an Azure chat on another deployment gets 128,000, and other providers keep their saved window`() = kotlinx.coroutines.test.runTest {
        val g = dev.locus.core.testing.TestGraph(backgroundScope, settings)
        assertEquals(128_000, g.directory.compactionWindow(azure.copy(model = "other-dep"), settings))
        assertEquals(64_000, g.directory.compactionWindow(azure, settings))
        // Another Azure-host address isn't Azure OpenAI: no assumed window, the saved one as before.
        assertNull(g.directory.compactionWindow(foundry.copy(model = "other"), settings))
        // #717: the saved 32,000 is the default's (mistral-large), not another model's.
        assertNull(compactionSetup(foundry.copy(model = "other"), settings, modelWindow = null).contextWindow)
        assertEquals(32_000, compactionSetup(foundry, settings, modelWindow = null).contextWindow)
        assertNull(compactionSetup(foundry.copy(contextWindow = null), settings).contextWindow)
    }

    @Test
    fun `the failure card measures the backup that ran, not the primary (#695)`() = kotlinx.coroutines.test.runTest {
        val g = dev.locus.core.testing.TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(bedrock.id).id
        val error = dev.locus.core.llm.LlmException("too long", httpStatus = 400)
        val fromBackup = dev.locus.core.agent.Outcome.Failed("too long", error, providerId = bedrock.id, model = "anthropic.claude-haiku-4-5")
        assertEquals(200_000, g.runner.runFailure(chat, fromBackup, bedrock)?.contextWindow)
        // Without a fallback the model is the primary's, with its saved window.
        val primary = dev.locus.core.agent.Outcome.Failed("too long", error, providerId = bedrock.id, model = bedrock.model)
        assertEquals(1_000_000, g.runner.runFailure(chat, primary, bedrock)?.contextWindow)
    }
}
