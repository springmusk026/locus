package dev.locus.core.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which requests ask for fast mode and what it costs (docs/design/cost.md, "Fast mode"). */
class FastModeTest {
    private val claude = ProviderConfig("p", "P", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5", fast = true)
    private val openAi = claude.copy(format = ApiFormat.OPENAI_RESPONSES, baseUrl = "https://api.openai.com/v1/", model = "gpt-6.2-sol")

    @Test
    fun `only when it is on, for a model that has it, on the maker's own API`() {
        for (config in listOf(claude, openAi, openAi.copy(format = ApiFormat.OPENAI_CHAT), openAi.copy(model = "gpt-5.5-2026-04-23"))) {
            assertTrue(FastMode.asked(config), config.model)
            assertFalse(FastMode.asked(config.copy(fast = false)), config.model)
            assertFalse(FastMode.asked(config.copy(baseUrl = "https://gateway.example/v1")), config.model)
            assertFalse(FastMode.asked(config.copy(maxOutputTokens = 60)), "a chat's title")
        }
        for (model in listOf("claude-opus-5-6", "claude-sonnet-5-5", "gpt-6.2-sol")) assertFalse(FastMode.asked(claude.copy(model = model)), model)
        for (model in listOf("gpt-5.5-pro", "gpt-5.4-nano", "claude-opus-5-5", "")) assertFalse(FastMode.asked(openAi.copy(model = model)), model)
        assertFalse(FastMode.asked(openAi.copy(format = ApiFormat.CHATGPT)), "a plan has no such price")
    }

    @Test
    fun `off is the default, also for a provider saved before`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val saved = json.encodeToString(ProviderConfig.serializer(), claude.copy(fast = false))
        assertFalse("fast" in saved)
        assertFalse(json.decodeFromString(ProviderConfig.serializer(), saved).fast)
    }

    @Test
    fun `the setting says how many times the price a model costs`() {
        assertEquals(2.0, FastMode.factor(claude.format, claude.baseUrl, claude.model))
        assertEquals(2.5, FastMode.factor(openAi.format, openAi.baseUrl, "gpt-5.5"))
        assertEquals(null, FastMode.factor(openAi.format, openAi.baseUrl, "gpt-5.5-pro"))
    }
}
