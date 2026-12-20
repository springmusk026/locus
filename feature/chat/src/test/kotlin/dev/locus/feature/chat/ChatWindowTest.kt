package dev.locus.feature.chat

import dev.locus.core.llm.CatalogModel
import dev.locus.core.llm.CatalogProvider
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** #671: the header's meter and `/context` know a Bedrock, Vertex or Azure chat's window with none saved. */
class ChatWindowTest {
    private val bedrock = ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "us.anthropic.claude-opus-5-5")
    private val vertex = ProviderConfig("v", "Vertex", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Vertex("my-project", "global").baseUrl, "claude-haiku-4-5@20251001")
    private val azure = ProviderConfig("az", "Azure OpenAI", ApiFormat.OPENAI_CHAT, "https://my-res.openai.azure.com/openai/v1", "prod-chat")
    private val openAi = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.2")
    private val catalog = ModelCatalogIndex(
        mapOf("openai" to CatalogProvider("https://api.openai.com/v1", mapOf("gpt-5.2" to CatalogModel(name = "GPT-5.2", context = 400_000)))),
    )

    @Test
    fun `cloud chats with no saved window show the documented one, a chosen model's too`() {
        assertEquals(1_000_000, chatWindow(bedrock, bedrock.model, emptyMap(), null))
        assertEquals(200_000, chatWindow(bedrock, "anthropic.claude-haiku-4-5", emptyMap(), null))
        assertEquals(200_000, chatWindow(vertex, vertex.model, emptyMap(), null))
        assertEquals(200_000, chatWindow(vertex, "claude-next-9", emptyMap(), null))
        assertEquals(500_000, chatWindow(bedrock.copy(contextWindow = 500_000), bedrock.model, emptyMap(), null))
    }

    @Test
    fun `an Azure deployment shows the catalogue's window for its name, else 128,000`() {
        assertEquals(128_000, chatWindow(azure, azure.model, emptyMap(), catalog))
        assertEquals(400_000, chatWindow(azure.copy(model = "gpt-5.2"), "gpt-5.2", emptyMap(), catalog))
        assertEquals(64_000, chatWindow(azure.copy(contextWindow = 64_000), azure.model, emptyMap(), catalog))
    }

    @Test
    fun `other providers show only the saved window of their default model, as before`() {
        assertNull(chatWindow(openAi, openAi.model, emptyMap(), catalog))
        assertEquals(272_000, chatWindow(openAi.copy(contextWindow = 272_000), openAi.model, emptyMap(), catalog))
        assertNull(chatWindow(openAi.copy(contextWindow = 272_000), "gpt-other", emptyMap(), catalog))
        assertNull(chatWindow(null, "x", emptyMap(), null))
    }
}
