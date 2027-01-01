package dev.locus.core.data.repository

import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.MessageStatRow
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals

/** Insights' spend from what each reply says about how it ran (docs/design/cost.md). */
class AnsweredInsightsTest {
    private val zone = ZoneOffset.UTC
    private val day = 24 * 60 * 60 * 1000L
    private val today = LocalDate.of(2026, 12, 20).atStartOfDay(zone).toInstant().toEpochMilli()
    private val settings = AppSettings(providers = listOf(ProviderConfig("p", "P", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "big")))
    private val chat = ConversationEntity(id = "c", title = "c", providerId = "p", systemPrompt = "", createdAt = today, updatedAt = today)
    private val prices = mapOf("big" to ModelPrice(10.0, 100.0), "small" to ModelPrice(1.0, 10.0))

    private fun cost(vararg requests: Pair<String, String>, pricesOn: Boolean = true): CostReport {
        val rows = requests.mapIndexed { i, (model, extra) ->
            MessageStatRow("c", "ASSISTANT", today + 1_000 + i, """{"input":100000,"output":10000$extra}""", providerId = "p", model = model)
        }
        return AnalyticsRepository.buildReport(
            AnalyticsPeriod.Week, today - 6 * day, today + day / 2, rows, emptyList(), listOf(chat), settings, emptyList(), zone,
            price = { _, model, _ -> prices[model].takeIf { pricesOn } }, pricesOn = pricesOn,
        ).cost
    }

    @Test
    fun `the model that answered sets the price, the asked one's stands in when it has none`() {
        val r = cost("small" to ""","askedModel":"big"""", "unlisted" to ""","askedModel":"big"""", "unlisted" to "")
        assertEquals(CostEstimate(2.2, priced = 2, unpriced = 1, rough = 1), r.month)
        assertEquals(CostEstimate(2.0, priced = 1, unpriced = 1, rough = 1), r.models.first { it.model == "unlisted" }.cost)
    }

    @Test
    fun `what was charged counts instead of the estimate, with prices off too`() {
        val charged = ""","chargedUsd":0.25"""
        assertEquals(CostEstimate(2.25, priced = 2, charged = 1), cost("big" to charged, "big" to "").month)
        val off = cost("big" to charged, "unlisted" to charged, pricesOn = false).month
        assertEquals(CostEstimate(0.5, priced = 2, charged = 2), off)
        assertEquals(true, off.allCharged)
    }

    @Test
    fun `another service tier is rough, an older reply is as it was`() {
        assertEquals(1, cost("big" to ""","serviceTier":"flex"""").period.rough)
        assertEquals(CostEstimate(2.0, priced = 1), cost("big" to "").period)
    }

    @Test
    fun `a picture without a price makes the spend a floor, and says so beside the priced ones`() {
        val r = cost("big" to ""","imageOutput":0""", "big" to "").month
        assertEquals(CostEstimate(4.0, priced = 2, atLeast = 1), r)
        assertEquals(true, r.partial)
    }
}
