package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ProviderConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelListerTest {
    private val seen = mutableListOf<HttpRequestData>()
    private fun client(body: String) = HttpClient(MockEngine { seen += it; respond(body) })

    @Test
    fun `openai-compatible lists chat models and hides embeddings`() = runTest {
        val config = ProviderConfig("p", "OpenAI", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", "")
        val models = ModelLister.list(client("""{"data":[{"id":"gpt-x"},{"id":"text-embedding-3"},{"id":"models/gemini-y"}]}"""), config, "k")
        assertEquals(listOf("gemini-y", "gpt-x"), models.map { it.id })
        assertEquals("https://api.openai.com/v1/models", seen.single().url.toString())
        assertEquals("Bearer k", seen.single().headers["Authorization"])
    }

    @Test
    fun `anthropic uses its headers and display names`() = runTest {
        val config = ProviderConfig("p", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "")
        val models = ModelLister.list(client("""{"data":[{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5"}],"has_more":false}"""), config, "k")
        assertEquals("Claude Opus 5.5", models.single().displayName)
        assertEquals("k", seen.single().headers["x-api-key"])
    }

    @Test
    fun `Bedrock and Vertex list their documented models with each one's context window, without a request (#671)`() = runTest {
        val bedrock = ProviderConfig("b", "Bedrock", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "")
        val vertex = ProviderConfig("v", "Vertex", ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Vertex("my-project", "global").baseUrl, "")
        for ((config, ids) in listOf(bedrock to AnthropicCloud.BEDROCK_MODELS, vertex to AnthropicCloud.VERTEX_MODELS)) {
            val models = ModelLister.list(client("{}"), config, "k")
            assertEquals(ids, models.map { it.id })
            models.forEach { m -> assertEquals(if ("haiku-4-5" in m.id) 200_000 else 1_000_000, m.contextWindow, m.id) }
        }
        assertTrue(seen.isEmpty())
    }

    @Test
    fun `Bedrock ids get their Claude model's abilities and window from the built-in rules`() {
        val caps = CapabilityRules.of(ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Bedrock("us-east-1").baseUrl, "us.anthropic.claude-opus-5-5")
        assertEquals(Support.YES, caps.tools)
        assertEquals(Support.YES, caps.vision)
        assertEquals(Support.YES, caps.reasoning)
        assertEquals(1_000_000, caps.contextWindow)
        assertEquals(200_000, CapabilityRules.of(ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Vertex("my-project", "eu").baseUrl, "claude-haiku-4-5@20251001").contextWindow)
        // Anthropic's own API keeps its rules: the window comes from its model list.
        assertNull(CapabilityRules.of(ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5").contextWindow)
    }
}
