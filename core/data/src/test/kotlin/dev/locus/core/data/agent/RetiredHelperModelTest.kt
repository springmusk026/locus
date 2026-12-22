package dev.locus.core.data.agent

import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A helper model the user chose that its maker switched off (#781): helpers fall back to the chat's own model, as
 * when the helper model can't serve, and say why; before the day, or on a planned retirement, nothing changes.
 */
class RetiredHelperModelTest {
    private val anthropic = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5")
    private val openAi = ProviderConfig("o", "OpenAI", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "gpt-6.2-sol")
    private val moonshot = ProviderConfig("k", "Kimi", ApiFormat.OPENAI_CHAT, "https://api.moonshot.ai/v1", "kimi-k3.1-pro")
    private val settings = AppSettings(providers = listOf(anthropic, openAi, moonshot), defaultProviderId = "a")

    private fun helperAt(g: TestGraph, at: String) =
        HelperModel(g.access, g.settingsRepository, g.usage, retirementNotices = RetirementNotices(null) { Instant.parse(at).toEpochMilli() })

    @Test
    fun `after the day the chat's own model does helper work, and the report can say why`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.settingsRepository.setHelperModel("o", "gpt-5")
        val before = helperAt(g, "2026-12-10T23:59:59Z")
        assertEquals("gpt-5", before.providerFor(anthropic)!!.model)
        assertNull(before.retiredChoice(anthropic, null))

        val after = helperAt(g, "2026-12-11T00:00:00Z")
        val picked = after.providerFor(anthropic)!!
        assertEquals("a", picked.id)
        assertEquals("claude-opus-5-5", picked.model)
        val (model, status) = assertNotNull(after.retiredChoice(anthropic, null))
        assertEquals("gpt-5", model)
        assertEquals("gpt-6.2-sol", status.retirement.replacement)
        val note = retiredHelperNote(model, status, picked.model)
        assertTrue(note.startsWith("OpenAI switched off GPT-5 on 11 December 2026. Its replacement is GPT-6.2 Sol."), note)
        assertTrue("chat's own model (Claude Opus 5.5)" in note, note)
        // The setting itself is untouched: only the user changes it.
        assertEquals("gpt-5", g.settingsRepository.current().helperModel)
    }

    @Test
    fun `a planned retirement keeps the helper model, whose failure then says so`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.settingsRepository.setHelperModel("k", "kimi-k2.6")
        val after = helperAt(g, "2027-02-01T00:00:00Z")
        assertEquals("kimi-k2.6", after.providerFor(anthropic)!!.model)
        assertNull(after.retiredChoice(anthropic, null))
    }
}
