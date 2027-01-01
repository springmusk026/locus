package dev.locus.feature.chat

import dev.locus.core.agent.SentView
import dev.locus.core.model.ApiFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SentSheetTest {
    private fun view(host: String?, format: ApiFormat, params: List<Pair<String, String>>, reported: Int?, model: String = "claude-opus-5-5") = SentView(
        format, "Anthropic", model, host, params, "sys", emptyList(), emptyList(),
        SentView.Estimate(1, 0, 0), reported, "{}",
    )

    @Test
    fun `request rows name the endpoint and list settings once`() {
        val rows = requestRows(testResources, view("api.anthropic.com", ApiFormat.ANTHROPIC_MESSAGES, listOf("model" to "claude-opus-5-5", "max_tokens" to "64000"), 12_345))
        assertEquals(listOf("Provider", "Model", "Model id", "Endpoint", "Format", "max_tokens", "Prompt tokens"), rows.map { it.first })
        // The model by name, its exact id (what the request carried) on the next row.
        assertEquals("Claude Opus 5.5", rows[1].second)
        assertEquals("claude-opus-5-5", rows[2].second)
        assertEquals("api.anthropic.com", rows[3].second)
        assertTrue(rows.last().second.startsWith("12"))
    }

    @Test
    fun `on device has no host`() {
        val rows = requestRows(testResources, view(null, ApiFormat.ON_DEVICE, emptyList(), null))
        assertEquals("On this phone", rows.first { it.first == "Endpoint" }.second)
        assertEquals("LiteRT-LM", rows.first { it.first == "Format" }.second)
    }

    @Test
    fun `a GGUF model is named, never by its gguf id`() {
        val rows = requestRows(testResources, view(null, ApiFormat.ON_DEVICE, emptyList(), null, model = "gguf:gemma-3-1b-it-q8_0"))
        assertEquals("Gemma 3 1B it", rows.first { it.first == "Model" }.second)
        // No gguf: key on screen: the name is enough for a local file.
        assertTrue(rows.none { it.first == "Model id" })
        assertEquals("llama.cpp (GGUF)", rows.first { it.first == "Format" }.second)
    }

    @Test
    fun `the request card ends with the cache line when the reply reported usage`() {
        val v = view("api.anthropic.com", ApiFormat.ANTHROPIC_MESSAGES, emptyList(), 10_000)
            .copy(reportedUsage = dev.locus.core.model.TokenUsage(10_000, 5, cacheRead = 9_000, cacheWrite = 1_000), cacheLifetime = "1h")
        val rows = requestRows(testResources, v)
        assertEquals("Cache" to "warm · 90% read · 1K written (1h)", rows.last())
        assertTrue(requestRows(testResources, view("api.anthropic.com", ApiFormat.ANTHROPIC_MESSAGES, emptyList(), 10_000)).none { it.first == "Cache" })
    }

    @Test
    fun `a request that cleared old tool results says how many, before the cache line`() {
        val v = view("api.openai.com", ApiFormat.OPENAI_RESPONSES, emptyList(), 10_000)
            .copy(reportedUsage = dev.locus.core.model.TokenUsage(10_000, 5), cleared = dev.locus.core.agent.ColdClearing.Cleared(12, 48_210))
        val rows = requestRows(testResources, v)
        assertEquals("Earlier tool results" to "12 cleared · ≈48.2k tokens saved", rows[rows.size - 2])
        assertEquals("Cache", rows.last().first)
        assertEquals("1 cleared · ≈900 tokens saved", requestRows(testResources, v.copy(cleared = dev.locus.core.agent.ColdClearing.Cleared(1, 900))).first { it.first == "Earlier tool results" }.second)
        assertTrue(requestRows(testResources, view("api.openai.com", ApiFormat.OPENAI_RESPONSES, emptyList(), 10_000)).none { it.first == "Earlier tool results" })
    }

    @Test
    fun `a Gemini 4 request says its cache writes are an estimate, and one with none reads as before`() {
        val gemini = view("generativelanguage.googleapis.com", ApiFormat.GEMINI, emptyList(), 10_000, model = "gemini-helium")
        val after = requestRows(testResources, gemini.copy(reportedUsage = dev.locus.core.model.TokenUsage(10_000, 5, cacheRead = 3_000, cacheWrite = 4_950)))
        assertTrue(after.any { it.first == "Cache" && it.second.endsWith("written, estimated") })
        assertTrue(after.any { it.first == "Cache writes" && "Google doesn't report" in it.second })
        val before = requestRows(testResources, gemini.copy(reportedUsage = dev.locus.core.model.TokenUsage(10_000, 5, cacheRead = 3_000)))
        assertEquals("Cache" to "warm · 30% read · 0 written", before.last())
    }

    @Test
    fun `the cost row gives the estimate or the reason there is none, and is left to the link with prices off`() {
        fun cost(cost: SentView.Cost?) = requestRows(testResources, view("openrouter.ai", ApiFormat.OPENAI_CHAT, emptyList(), 10_000).copy(cost = cost)).firstOrNull { it.first == "Cost" }?.second
        assertEquals("≈$0.09 · estimate from models.dev prices", cost(SentView.Cost.Known(0.087)))
        assertEquals("$0.09 · charged by OpenRouter", cost(SentView.Cost.Known(0.087, charged = true)))
        assertTrue(cost(SentView.Cost.Known(0.087, rough = true))!!.startsWith("≈$0.09 · estimate from models.dev prices · rough, because"))
        assertEquals("≈$0.09+ · estimate from models.dev prices · at least this much, because not every price is known", cost(SentView.Cost.Known(0.087, atLeast = true)))
        assertTrue(cost(SentView.Cost.NoPrice("openrouter/auto"))!!.startsWith("models.dev lists no price for"))
        assertTrue(cost(SentView.Cost.NotLoaded)!!.startsWith("Model prices haven't loaded yet"))
        assertEquals(null, cost(SentView.Cost.PricesOff))
        assertEquals(null, cost(null))
    }
}
