package dev.locus.core.model

import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The retirement table (#781): each row on both sides of its day, its hosts only, and exact ids only. */
class ModelRetirementsTest {
    private val openAi = "https://api.openai.com/v1"
    private val anthropic = "https://api.anthropic.com"
    private val moonshot = "https://api.moonshot.ai/v1"

    private fun at(text: String): Instant = Instant.parse(text)

    private fun status(model: String, now: String, baseUrl: String = openAi, format: ApiFormat = ApiFormat.OPENAI_RESPONSES) =
        ModelRetirements.status(format, baseUrl, model, at(now))

    @Test
    fun `each firm day starts at midnight UTC`() {
        val cases = listOf(
            Triple("gpt-4o", "2027-01-14", "gpt-6-luna"),
            Triple("gpt-4.1-mini-2025-04-14", "2027-01-14", "gpt-6-luna"),
            Triple("gpt-5.4-nano", "2027-04-01", "gpt-6-luna"),
            Triple("gpt-5.1", "2027-04-01", "gpt-6.2-sol"),
            Triple("gpt-5.3-codex", "2027-04-01", "gpt-6.2-sol"),
            Triple("gpt-5", "2026-12-11", "gpt-6.2-sol"),
            Triple("o3-pro-2025-06-10", "2026-12-11", "gpt-6.2-sol"),
            Triple("gpt-5-mini", "2026-12-11", "gpt-6.1-terra"),
            Triple("gpt-5-nano-2025-08-07", "2026-12-11", "gpt-6-luna"),
        )
        for ((id, day, replacement) in cases) {
            val before = assertNotNull(status(id, "${LocalDate.parse(day).minusDays(1)}T23:59:59Z"), id)
            assertEquals(RetirementPhase.BEFORE, before.phase, id)
            assertEquals(replacement, before.retirement.replacement, id)
            assertEquals(RetirementPlan.FIRM, before.retirement.plan, id)
            assertEquals(RetirementPhase.AFTER, status(id, "${day}T00:00:00Z")?.phase, id)
        }
        val opus = assertNotNull(status("claude-opus-4-5-20251101", "2027-01-21T23:59:59Z", anthropic, ApiFormat.ANTHROPIC_MESSAGES))
        assertEquals(RetirementPhase.BEFORE, opus.phase)
        assertEquals("claude-opus-5-5", opus.retirement.replacement)
        assertTrue(status("claude-opus-4-5", "2027-01-22T00:00:00Z", anthropic, ApiFormat.ANTHROPIC_MESSAGES)!!.after)
        val sonnet = assertNotNull(status("claude-sonnet-4-5", "2026-11-30T00:00:00Z", anthropic, ApiFormat.ANTHROPIC_MESSAGES))
        assertTrue(sonnet.after)
        assertEquals("claude-sonnet-5-6", sonnet.retirement.replacement)
        assertFalse(status("claude-sonnet-4-5-20250929", "2026-11-29T23:59:59Z", anthropic, ApiFormat.ANTHROPIC_MESSAGES)!!.after)
    }

    @Test
    fun `the planned Kimi rows are after only from the first of January`() {
        for (id in listOf("kimi-k2.6", "kimi-k2.7-code", "kimi-k2.7-code-highspeed")) {
            val last = assertNotNull(status(id, "2026-12-31T23:59:59Z", moonshot, ApiFormat.OPENAI_CHAT), id)
            assertEquals(RetirementPlan.PLANNED, last.retirement.plan)
            assertEquals(RetirementPhase.BEFORE, last.phase, id)
            assertEquals("kimi-k3.1-pro", last.retirement.replacement)
            assertEquals(RetirementPhase.AFTER, status(id, "2027-01-01T00:00:00Z", moonshot, ApiFormat.OPENAI_CHAT)?.phase, id)
            assertNotNull(status(id, "2027-01-01T00:00:00Z", "https://api.moonshot.cn/v1", ApiFormat.OPENAI_CHAT), id)
        }
        // Its Anthropic-compatible address is Moonshot's own host too.
        assertNotNull(status("kimi-k2.6", "2026-12-01T00:00:00Z", "https://api.moonshot.ai/anthropic", ApiFormat.ANTHROPIC_MESSAGES))
    }

    @Test
    fun `it warns from sixty days before the day`() {
        assertFalse(status("gpt-4o", "2026-11-14T23:59:59Z")!!.warn)
        assertTrue(status("gpt-4o", "2026-11-15T00:00:00Z")!!.warn)
        assertTrue(status("gpt-5", "2027-06-01T00:00:00Z")!!.warn)
        assertFalse(status("kimi-k2.6", "2026-11-01T23:59:59Z", moonshot, ApiFormat.OPENAI_CHAT)!!.warn)
        assertTrue(status("kimi-k2.6", "2026-11-02T00:00:00Z", moonshot, ApiFormat.OPENAI_CHAT)!!.warn)
    }

    @Test
    fun `only the maker's own API host counts`() {
        val now = "2027-02-01T00:00:00Z"
        val elsewhere = listOf(
            "https://my-resource.openai.azure.com/openai/v1" to ApiFormat.OPENAI_RESPONSES,
            "https://openrouter.ai/api/v1" to ApiFormat.OPENAI_CHAT,
            "http://192.168.1.20:8080/v1" to ApiFormat.OPENAI_CHAT,
            "http://api.openai.com/v1" to ApiFormat.OPENAI_CHAT,
            "https://api.openai.com.example.net/v1" to ApiFormat.OPENAI_CHAT,
            "https://chatgpt.com/backend-api/codex" to ApiFormat.CHATGPT,
            // The ChatGPT plan sign-in, whatever address it has.
            openAi to ApiFormat.CHATGPT,
        )
        for ((url, format) in elsewhere) assertNull(status("gpt-4o", now, url, format), url)
        assertNotNull(status("gpt-4o", now, openAi, ApiFormat.OPENAI_CHAT))
        assertNotNull(status("gpt-4o", now, "https://API.openai.com/v1/", ApiFormat.OPENAI_RESPONSES))
        // Claude on Bedrock and Vertex, and Claude ids through OpenAI's host.
        assertNull(status("claude-opus-4-5", now, AnthropicCloud.Bedrock("us-east-1").baseUrl, ApiFormat.ANTHROPIC_MESSAGES))
        assertNull(status("claude-opus-4-5", now, AnthropicCloud.Vertex("my-project", "global").baseUrl, ApiFormat.ANTHROPIC_MESSAGES))
        assertNull(status("claude-opus-4-5", now, openAi, ApiFormat.OPENAI_CHAT))
        assertNull(status("kimi-k2.6", now, "https://openrouter.ai/api/v1", ApiFormat.OPENAI_CHAT))
        assertNull(status("gpt-4o", now, openAi, ApiFormat.ON_DEVICE))
    }

    @Test
    fun `ids match exactly, in any case, never by prefix`() {
        val now = "2027-02-01T00:00:00Z"
        assertNotNull(status("GPT-4o-Mini", now))
        assertNotNull(status(" gpt-4o-2024-11-20 ", now))
        for (id in listOf("gpt-4o-mini-tts", "gpt-4o-audio-preview", "gpt-4o-audio", "gpt-4.1-nano", "gpt-4o-2024-05-13", "gpt-5.4-mini", "gpt-5.2", "o3-mini", "gpt-6-luna", "kimi-k2.6-turbo")) {
            assertNull(status(id, now), id)
        }
        assertNull(status("claude-opus-4-5-20990101", now, anthropic, ApiFormat.ANTHROPIC_MESSAGES))
        assertNull(status("claude-opus-4-6", now, anthropic, ApiFormat.ANTHROPIC_MESSAGES))
    }

    @Test
    fun `a provider's default model is looked up, or the model it was given`() {
        val p = ProviderConfig(id = "o", name = "OpenAI", format = ApiFormat.OPENAI_RESPONSES, baseUrl = openAi, model = "gpt-4.1")
        assertEquals("gpt-6-luna", ModelRetirements.status(p, at("2026-12-22T00:00:00Z"))?.retirement?.replacement)
        assertNull(ModelRetirements.status(p, at("2026-12-22T00:00:00Z"), model = "gpt-6.2-sol"))
    }
}
