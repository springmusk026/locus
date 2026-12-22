package dev.locus.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** core/model's tables as the providers' pages had them on 2026-12-22 (#781). */
class ModelTables781Test {
    private val anthropic = "https://api.anthropic.com"

    @Test
    fun `Opus 5_6 and Sonnet 5_6 default to medium effort, Sonnet 5_5 stays high`() {
        assertEquals(Effort.MEDIUM, Effort.modelDefault(ApiFormat.ANTHROPIC_MESSAGES, anthropic, "claude-opus-5-6"))
        assertEquals(Effort.MEDIUM, Effort.modelDefault(ApiFormat.ANTHROPIC_MESSAGES, anthropic, "claude-sonnet-5-6"))
        assertEquals(Effort.MEDIUM, Effort.modelDefault(ApiFormat.ANTHROPIC_MESSAGES, AnthropicCloud.Vertex("my-project", "global").baseUrl, "claude-sonnet-5-6"))
        assertEquals(Effort.HIGH, Effort.modelDefault(ApiFormat.ANTHROPIC_MESSAGES, anthropic, "claude-sonnet-5-5"))
    }

    @Test
    fun `Gemini Helium thinks at high by default`() {
        assertEquals(Effort.HIGH, Effort.modelDefault(ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "gemini-helium"))
        assertEquals(Effort.HIGH, Effort.modelDefault(ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "models/gemini-helium"))
    }

    @Test
    fun `Vertex lists Opus 5_6 and Sonnet 5_6 with a 1M window, Bedrock doesn't list them`() {
        for (id in listOf("claude-opus-5-6", "claude-sonnet-5-6")) {
            assertTrue(id in AnthropicCloud.VERTEX_MODELS, id)
            assertFalse("anthropic.$id" in AnthropicCloud.BEDROCK_MODELS, id)
            assertEquals(1_000_000, AnthropicCloud.documentedContextWindow(id), id)
            assertEquals(1_000_000, AnthropicCloud.contextWindow(id), id)
        }
    }

    @Test
    fun `a new Anthropic provider starts on Opus 5_6, Bedrock and Vertex stay on 5_5`() {
        fun model(name: String) = ProviderPresets.all.single { it.name == name }.model
        assertEquals("claude-opus-5-6", model("Anthropic"))
        assertEquals("anthropic.claude-opus-5-5", model(ProviderPresets.BEDROCK))
        assertEquals("claude-opus-5-5", model(ProviderPresets.VERTEX))
    }
}
