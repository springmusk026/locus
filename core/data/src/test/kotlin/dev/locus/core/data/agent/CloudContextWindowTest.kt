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
        assertEquals(500_000, compactionSetup(claude(bedrockUrl, "anthropic.claude-opus-5-5").copy(contextWindow = 500_000), settings).contextWindow)
    }

    @Test
    fun `an Azure deployment with no saved window gets the catalogue's figure for its name, else 128,000`() {
        assertEquals(128_000, compactionSetup(azure("prod-chat"), settings).contextWindow)
        assertEquals(102_400, compactionSetup(azure("prod-chat"), settings).limit)
        // A deployment named after its base model: what the catalogue knows of that name (compactionWindow).
        assertEquals(400_000, compactionSetup(azure("gpt-5.6"), settings, modelWindow = 400_000).contextWindow)
        assertEquals(64_000, compactionSetup(azure("prod-chat", window = 64_000), settings, modelWindow = 400_000).contextWindow)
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
        assertEquals(32_000, compactionSetup(other.copy(contextWindow = 32_000), settings).contextWindow)
    }
}
