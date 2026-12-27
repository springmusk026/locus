package dev.locus.core.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which names in a reply are the model asked for, and which are another one (docs/design/cost.md). */
class ServedModelTest {
    @Test
    fun `snapshots, aliases and other spellings are the model asked for`() {
        val same = listOf(
            "gpt-5.5" to "gpt-5.5-2026-04-23",
            "gpt-5.6" to "gpt-5.6-sol",
            "GPT-5.5" to " gpt-5.5 ",
            "openai/gpt-5.5" to "gpt-5.5-2026-04-23",
            "anthropic/claude-sonnet-4.5" to "anthropic/claude-4.5-sonnet-20250929",
            "anthropic/claude-sonnet-5.5" to "anthropic/claude-sonnet-5.5-20260301",
            "models/gemini-3.8-flash" to "gemini-3.8-flash",
            "gemini-3.8-flash" to "gemini-3.8-flash-001",
            "gemini-3-pro-preview" to "gemini-3-pro-preview-11-2025",
            "gemini-flash-latest" to "gemini-3.8-flash",
            "chat-latest" to "gpt-6.2-sol",
            "deepseek-flash" to "DeepSeek-V4.1-Flash-1214",
            "mistral-large" to "mistral-large-2411",
            "grok-4" to "grok-4-0709",
            "deepseek/deepseek-chat:free" to "deepseek/deepseek-chat",
            "llama3" to "llama3:latest",
            "gpt-4-0613" to "gpt-4-20230613",
        )
        for ((asked, answered) in same) assertNull(ServedModel.other(asked, answered), "$asked → $answered")
    }

    @Test
    fun `another size, version, family or pinned snapshot is another model`() {
        val other = listOf(
            "gpt-5.5" to "gpt-5.5-mini",
            "gpt-5.5-mini" to "gpt-5.5",
            "gpt-5.6" to "gpt-5.6-luna",
            "gpt-5.1" to "gpt-5",
            "gpt-5.1" to "gpt-1.5",
            "gemini-2.5-flash" to "gemini-3.8-flash",
            "deepseek-v4-flash" to "deepseek-v4.1-flash",
            "anthropic/claude-sonnet-5.5" to "openai/gpt-5.5",
            "gpt-4o-2024-08-06" to "gpt-4o-2024-11-20",
            "llama3:70b" to "llama3:8b",
        )
        for ((asked, answered) in other) assertEquals(answered, ServedModel.other(asked, answered), "$asked → $answered")
    }

    @Test
    fun `a reply that names no model, or a router, says nothing`() {
        for (answered in listOf(null, "", " ", "openrouter/auto")) assertNull(ServedModel.other("gpt-5.5", answered))
    }

    @Test
    fun `the model asked for is told from a backup's label and a router`() {
        assertEquals("gpt-5.5", ReplyInfo("p", "gpt-5.5-mini", fallbackFrom = "gpt-5.5").askedModel)
        assertEquals("openrouter/auto", ReplyInfo("p", "gpt-5.5", fallbackFrom = "openrouter/auto").askedModel)
        assertNull(ReplyInfo("p", "gpt-5.5", fallbackFrom = "openrouter/auto").switchedFrom)
        assertEquals("gpt-x", ReplyInfo("p", "gpt-x", fallbackFrom = "claude-x (Anthropic)").askedModel)
        assertNull(ReplyInfo("p", "gpt-x", fallbackFrom = "claude-x (Anthropic)").switchedFrom)
    }
}
