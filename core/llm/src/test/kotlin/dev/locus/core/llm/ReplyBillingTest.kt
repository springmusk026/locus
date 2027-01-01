package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The model and the service tier a reply names, read by each adapter from hand-written streams (docs/design/cost.md). */
class ReplyBillingTest {
    private val request = ChatRequest("sys", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())

    private fun chat(model: String?, tier: String?): String {
        val named = listOfNotNull(model?.let { """"model":"$it"""" }, tier?.let { """"service_tier":"$it"""" }).joinToString("") { "$it," }
        return sse(
            null to """{$named"choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}""",
            null to """{$named"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":10,"total_tokens":110}}""",
            null to "[DONE]",
        )
    }

    private fun responses(model: String?, tier: String?, status: String = "completed"): String {
        val named = listOfNotNull(model?.let { """"model":"$it"""" }, tier?.let { """"service_tier":"$it"""" }).joinToString("") { "$it," }
        val response = """{$named"status":"$status","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":100,"output_tokens":10}}"""
        return sse("response.$status" to """{"type":"response.$status","response":$response}""")
    }

    private fun gemini(model: String?, tier: String?): String {
        val named = model?.let { """"modelVersion":"$it",""" }.orEmpty()
        val served = tier?.let { ""","serviceTier":"$it"""" }.orEmpty()
        return sse(
            null to """{$named"candidates":[{"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":10$served}}""",
        )
    }

    private class Wire(val asked: String, val format: ApiFormat, val url: String, val body: (String?, String?) -> String)

    private val wires = listOf(
        Wire("gpt-5.5", ApiFormat.OPENAI_CHAT, "https://api.openai.com/v1", ::chat),
        Wire("gpt-5.5", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1") { m, t -> responses(m, t) },
        Wire("gemini-3.8-pro", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", ::gemini),
    )

    private suspend fun Wire.turn(model: String?, tier: String? = null, asked: String = this.asked, url: String = this.url): AssistantTurn {
        val config = ProviderConfig("p", "P", format, url, asked)
        val client = RecordingEngine(body = body(model, tier)).client
        val adapter = when (format) {
            ApiFormat.OPENAI_CHAT -> OpenAiChatModel(client, config, "k")
            ApiFormat.GEMINI -> GeminiChatModel(client, config, "k")
            else -> OpenAiResponsesModel(client, config, "k")
        }
        return (adapter.stream(request).toList().last() as ChatEvent.Completed).turn
    }

    @Test
    fun `the asked model, its dated snapshot or no name isn't another model`() = runTest {
        for (w in wires) for (name in listOf(w.asked, "${w.asked}-2026-04-23", null, "")) {
            val turn = w.turn(name)
            assertNull(turn.servedModel, "${w.format}: $name")
            assertNull(turn.usage!!.askedModel, "${w.format}: $name")
        }
    }

    @Test
    fun `another model is named, with the asked one kept for its price`() = runTest {
        for (w in wires) {
            val turn = w.turn("${w.asked}-mini")
            assertEquals("${w.asked}-mini", turn.servedModel, "${w.format}")
            assertEquals(w.asked, turn.usage!!.askedModel, "${w.format}")
        }
    }

    @Test
    fun `a service tier is kept unless it is the standard one`() = runTest {
        for (w in wires) {
            for (tier in listOf(null, "default", "standard", "auto")) assertNull(w.turn(w.asked, tier).usage!!.serviceTier, "${w.format}: $tier")
            assertEquals("flex", w.turn(w.asked, "flex").usage!!.serviceTier, "${w.format}")
            assertEquals("brand-new", w.turn(w.asked, "BRAND-NEW").usage!!.serviceTier, "${w.format}")
        }
    }

    @Test
    fun `a deployment's or a local server's own names aren't another model`() = runTest {
        for (url in listOf("https://res.openai.azure.com/openai/v1", "http://192.168.1.20:1234/v1", "http://localhost:11434/v1")) {
            for (w in wires.take(2)) assertNull(w.turn("gpt-5.5-2026-04-23", asked = "my-deployment", url = url).servedModel, "${w.format} $url")
        }
    }

    @Test
    fun `a router has no price to fall back on`() = runTest {
        val turn = wires.first().turn("openai/gpt-5.5", asked = "openrouter/auto", url = "https://openrouter.ai/api/v1")
        assertEquals("openai/gpt-5.5", turn.servedModel)
        assertNull(turn.usage!!.askedModel)
    }

    /** What a reply with [usage] fields added to its usage says was charged, from the provider at [url]. */
    private suspend fun charged(url: String, usage: String, format: ApiFormat = ApiFormat.OPENAI_CHAT): Double? {
        val asked = "openai/gpt-5.5"
        val body = if (format == ApiFormat.OPENAI_CHAT) chat(asked, null).replace(""""total_tokens":110""", """"total_tokens":110,$usage""")
        else responses(asked, null).replace(""""output_tokens":10""", """"output_tokens":10,$usage""")
        return Wire(asked, format, url) { _, _ -> body }.turn(asked).usage!!.chargedUsd
    }

    @Test
    fun `OpenRouter's charge is read in both formats`() = runTest {
        for (format in listOf(ApiFormat.OPENAI_CHAT, ApiFormat.OPENAI_RESPONSES)) {
            assertEquals(0.0123, charged("https://openrouter.ai/api/v1", """"cost":0.0123,"is_byok":false""", format), "$format")
            assertEquals(0.0, charged("https://openrouter.ai/api/v1", """"cost":0""", format), "$format: a free model")
            assertEquals(0.5, charged("https://eu.openrouter.ai/api/v1", """"cost":0.5""", format), "$format: its own subdomain")
        }
    }

    @Test
    fun `a cost from another host, with the user's own key, or that isn't an amount isn't a charge`() = runTest {
        for (url in listOf("https://gateway.example.com/v1", "https://openrouter.ai.example.com/v1", "https://notopenrouter.ai/v1", "http://openrouter.ai/api/v1")) {
            assertNull(charged(url, """"cost":0.0123"""), url)
        }
        for (usage in listOf(""""cost":0.0006,"is_byok":true""", """"cost":null""", """"cost":-1""", """"cost":"free"""", """"cost_details":{}""")) {
            assertNull(charged("https://openrouter.ai/api/v1", usage), usage)
        }
    }

    @Test
    fun `a failed request's bill names the model too`() = runTest {
        val config = ProviderConfig("p", "P", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-5.5")
        val body = responses("gpt-5.5-mini", "flex", status = "failed")
        val bill = OpenAiResponsesModel(RecordingEngine(body = body).client, config, "k").stream(request).catch { }.toList().last() as ChatEvent.UsageSoFar
        assertEquals("gpt-5.5-mini", bill.servedModel)
        assertEquals("gpt-5.5", bill.usage.askedModel)
        assertEquals("flex", bill.usage.serviceTier)
    }

    private suspend fun claude(named: String, usage: String = "", url: String = "https://api.anthropic.com", asked: String = "claude-opus-5-5"): AssistantTurn {
        val body = sse(
            null to """{"type":"message_start","message":{"id":"m","model":"$named","usage":{"input_tokens":100,"output_tokens":1$usage}}}""",
            null to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"ok"}}""",
            null to """{"type":"content_block_stop","index":0}""",
            null to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":10}}""",
            null to """{"type":"message_stop"}""",
        )
        val config = ProviderConfig("p", "P", ApiFormat.ANTHROPIC_MESSAGES, url, asked)
        return (AnthropicChatModel(RecordingEngine(body = body).client, config, "k").stream(request).toList().last() as ChatEvent.Completed).turn
    }

    @Test
    fun `the Messages format names the model too, with its snapshot date or as another one`() = runTest {
        for (same in listOf("claude-opus-5-5", "claude-opus-5-5-20261001")) assertNull(claude(same).servedModel, same)
        val other = claude("glm-5.5", url = "https://gateway.example.com", asked = "claude-opus-5-5")
        assertEquals("glm-5.5", other.servedModel)
        assertEquals("claude-opus-5-5", other.usage!!.askedModel)
        // On Microsoft Foundry the request names a deployment.
        assertNull(claude("claude-opus-5-5", url = "https://res.services.ai.azure.com/anthropic", asked = "my-claude").servedModel)
    }

    @Test
    fun `fast mode is a tier of its own, and Anthropic's Priority Tier isn't the dearer one of others`() = runTest {
        suspend fun tier(usage: String) = claude("claude-opus-5-5", usage).usage!!.serviceTier
        assertEquals("fast", tier(""","speed":"fast","service_tier":"standard""""))
        assertNull(tier(""","speed":"standard","service_tier":"standard""""))
        assertEquals("commitment", tier(""","service_tier":"priority""""))
        assertNull(tier(""))
    }
}
