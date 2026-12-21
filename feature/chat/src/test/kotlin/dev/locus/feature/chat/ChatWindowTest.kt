package dev.locus.feature.chat

import dev.locus.core.llm.CatalogModel
import dev.locus.core.llm.CatalogProvider
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.llm.RemoteModel
import dev.locus.core.data.repository.ModelList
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
    fun `other providers show the saved window on their default model, else the model's own when known`() {
        // No window saved: the catalogue's for the default model (#717; it was none before).
        assertEquals(400_000, chatWindow(openAi, openAi.model, emptyMap(), catalog))
        assertEquals(272_000, chatWindow(openAi.copy(contextWindow = 272_000), openAi.model, emptyMap(), catalog))
        assertNull(chatWindow(openAi.copy(contextWindow = 272_000), "gpt-other", emptyMap(), catalog))
        assertNull(chatWindow(null, "x", emptyMap(), null))
    }
}

/** #717: a chat switched to another model of an OpenAI-compatible provider shows that model's window, not the default's. */
class SwitchedModelWindowTest {
    private val compatible = ProviderConfig("c", "Compatible", ApiFormat.OPENAI_CHAT, "https://api.example.com/v1", "big", contextWindow = 1_000_000)
    private val lists = mapOf("c" to ModelList.Loaded(listOf(RemoteModel("big"), RemoteModel("small", contextWindow = 128_000), RemoteModel("mystery"))))

    @Test
    fun `the meter shows the switched model's listed window, the saved one on the default, and none when unknown`() {
        assertEquals(128_000, chatWindow(compatible, "small", lists, null))
        assertEquals(1_000_000, chatWindow(compatible, "big", lists, null))
        assertNull(chatWindow(compatible, "mystery", lists, null))
        assertNull(chatWindow(compatible, "unlisted", emptyMap(), null))
    }

    @Test
    fun `a window of 0 or less counts as unknown`() {
        val zero = mapOf("c" to ModelList.Loaded(listOf(RemoteModel("small", contextWindow = 0))))
        assertNull(chatWindow(compatible, "small", zero, null))
    }
}

/** The meter's window and compaction's follow one rule ([dev.locus.core.model.PlatformContextWindow.forModel]). */
class ChatWindowRuleTest {
    @Test
    fun `a Bedrock chat on another model than the saved default shows that model's window`() {
        val bedrock = ProviderConfig("b", "B", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "anthropic.claude-opus-5-5", contextWindow = 1_000_000)
        assertEquals(1_000_000, chatWindow(bedrock, bedrock.model, emptyMap(), null))
        assertEquals(200_000, chatWindow(bedrock, "anthropic.claude-haiku-4-5", emptyMap(), null))
    }

    @Test
    fun `providers at other Azure-host addresses show only their saved window, as before`() {
        val foundry = ProviderConfig("f", "F", ApiFormat.OPENAI_CHAT, "https://my-res.services.ai.azure.com/models", "mistral-large")
        assertNull(chatWindow(foundry, foundry.model, emptyMap(), null))
        assertEquals(32_000, chatWindow(foundry.copy(contextWindow = 32_000), foundry.model, emptyMap(), null))
    }
}
