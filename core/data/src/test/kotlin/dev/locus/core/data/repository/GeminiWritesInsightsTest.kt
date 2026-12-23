package dev.locus.core.data.repository

import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.MessageStatRow
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.GEMINI_BASE_URL
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Insights marks the cache writes it shows for Gemini 4 as Locus's estimate (#784); reported ones stay unmarked. */
class GeminiWritesInsightsTest {
    private val zone = ZoneOffset.UTC
    private val day = 24 * 60 * 60 * 1000L
    private val today = LocalDate.of(2027, 1, 20).atStartOfDay(zone).toInstant().toEpochMilli()
    private val settings = AppSettings(
        providers = listOf(
            ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-neon"),
            ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "google/gemini-4-neon"),
            ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-x"),
        ),
    )
    private val chat = ConversationEntity(id = "c", title = "c", providerId = "g", systemPrompt = "", createdAt = today, updatedAt = today)

    private fun usage(write: Int) = """{"input":10000,"output":5,"cacheWrite":$write}"""

    @Test
    fun `only the Gemini 4 writes count as estimated`() {
        val messages = listOf(
            MessageStatRow("c", "ASSISTANT", today + 1_000, usage(7_950), providerId = "g", model = "gemini-4-neon"),
            MessageStatRow("c", "ASSISTANT", today + 2_000, usage(300), providerId = "r", model = "google/gemini-4-neon"),
            MessageStatRow("c", "ASSISTANT", today + 3_000, usage(400), providerId = "a", model = "claude-x"),
            MessageStatRow("c", "ASSISTANT", today + 4_000, usage(0), providerId = "g", model = "gemini-4-neon"),
        )
        val r = AnalyticsRepository.buildReport(AnalyticsPeriod.Week, today - 6 * day, today + day / 2, messages, emptyList(), listOf(chat), settings, emptyList(), zone)
        assertEquals(8_650, r.tokens.cacheWrite)
        assertEquals(7_950, r.tokens.cacheWriteEstimated)
        assertTrue(r.cost.writesEstimated)
    }

    @Test
    fun `requests that broke off show how much of them Locus estimated`() {
        val rows = listOf(
            // Read as written before the field existed, wholly estimated, and only its output raised.
            MessageStatRow("c", "ASSISTANT", today + 1_000, """{"input":1000,"output":50}""", providerId = "a", model = "claude-x"),
            MessageStatRow("c", "ASSISTANT", today + 2_000, """{"input":400,"output":10,"estimated":410}""", providerId = "a", model = "claude-x"),
            MessageStatRow("c", "ASSISTANT", today + 3_000, """{"input":900,"output":100,"estimated":100}""", providerId = "a", model = "claude-x"),
        )
        val r = AnalyticsRepository.buildReport(AnalyticsPeriod.Week, today - 6 * day, today + day / 2, rows, emptyList(), listOf(chat), settings, emptyList(), zone)
        assertEquals(2_460, r.tokens.total)
        assertEquals(510, r.tokens.estimated)
    }

    @Test
    fun `an estimated write outside the selected week still marks the 30-day spend`() {
        fun report(write: Int): AnalyticsReport {
            val row = MessageStatRow("c", "ASSISTANT", today - 10 * day, usage(write), providerId = "g", model = "gemini-4-neon")
            return AnalyticsRepository.buildReport(
                AnalyticsPeriod.Week, today - 6 * day, today + day / 2, listOf(row), emptyList(), listOf(chat), settings, emptyList(), zone,
            )
        }
        assertTrue(report(7_950).cost.writesEstimated)
        assertFalse(report(0).cost.writesEstimated)
    }
}
