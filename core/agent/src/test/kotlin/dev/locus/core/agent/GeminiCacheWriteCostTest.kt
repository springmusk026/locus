package dev.locus.core.agent

import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.GeminiCacheWrites
import dev.locus.core.llm.GeminiChatModel
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.llm.wireBody
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.GEMINI_BASE_URL
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.Role
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.TokenUsage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Gemini 4's cache writes in what Locus counts (#784): budgets, receipts and "What was sent" follow the estimate
 * and the catalogue's price, each with a fixed clock on both sides of 2027-01-12.
 */
class GeminiCacheWriteCostTest {
    private val before = GeminiCacheWrites.BILLED_FROM_MS - 1
    private val after = GeminiCacheWrites.BILLED_FROM_MS
    private val gemini = ProviderConfig("g", "Google Gemini", ApiFormat.GEMINI, GEMINI_BASE_URL, "gemini-4-neon")
    private val catalogue = """{"google":{"models":{"gemini-4-neon":{"cost":{"input":2,"output":12,"cache_read":0.1}}}}}"""

    private fun index(at: Long) = ModelCatalogIndex(ModelCatalogIndex.parseModelsDev(catalogue).providers, now = { at })

    /** A 100,000-token prompt with nothing cached, as the adapter reports it for a request made at [at]. */
    private fun reported(at: Long) = GeminiCacheWrites { at }.withEstimate(TokenUsage(input = 100_000, output = 0), gemini.model, writesOff = false, at = at)

    private fun budget(at: Long) = RunBudget(
        TaskBudget(costUsd = 0.24),
        price = { _, model, _ -> index(at).lookup(gemini.baseUrl, gemini.format, model ?: gemini.model)?.price },
        costKnown = true,
        clock = { at },
        estimatedWrites = { _, model -> GeminiCacheWrites.estimated(gemini.format, model, gemini.baseUrl) },
    )

    @Test
    fun `the cost limit is reached after the date by the same request that stays under it before`() {
        val earlier = budget(before).apply { record(reported(before), gemini.id, gemini.model) }
        // 100,000 tokens at $2 a million.
        assertEquals(0.2, earlier.meter().costUsd!!, 1e-9)
        assertNull(earlier.exceeded())
        assertFalse(earlier.meter().writesEstimated)

        val later = budget(after).apply { record(reported(after), gemini.id, gemini.model) }
        // The last 2,050 tokens at $2, the other 97,950 written at 1.25 x $2.
        assertEquals((2_050 * 2.0 + 97_950 * 2.5) / 1e6, later.meter().costUsd!!, 1e-9)
        assertEquals(BudgetLimit.COST, later.exceeded())
        assertTrue(later.meter().writesEstimated, "the sheet says the writes are an estimate")
    }

    @Test
    fun `a request recorded before the date keeps its old cost when priced after it`() {
        val old = reported(before)
        assertEquals(0, old.cacheWrite)
        val then = index(before).lookup(gemini.baseUrl, gemini.format, gemini.model)!!.price!!.cost(old)
        val now = index(after).lookup(gemini.baseUrl, gemini.format, gemini.model)!!.price!!.cost(old)
        assertEquals(then, now)
        assertEquals(0.2, now, 1e-9)
    }

    @Test
    fun `a receipt with Gemini 4 writes says they are estimated, and one without doesn't`() {
        val start = 1_000L
        fun path(usage: TokenUsage) = listOf(
            Message("u", "c", Role.USER, listOf(Part.Text("go")), start),
            Message("a", "c", Role.ASSISTANT, listOf(Part.Text("done")), start + 10, ApiFormat.GEMINI, usage = usage, reply = ReplyInfo(gemini.id, gemini.model)),
        )
        val record = TaskRecord("t", "c", start, start + 100, TaskOutcome.DONE)
        val price = { _: String?, model: String?, _: Long -> index(after).lookup(gemini.baseUrl, gemini.format, model ?: gemini.model)?.price }
        val written = TaskReceipts.build(listOf(record), path(reported(after)), price = price).single()
        assertTrue(written.cost!!.writesEstimated)
        assertEquals((2_050 * 2.0 + 97_950 * 2.5) / 1e6, written.cost!!.usd, 1e-9)
        assertFalse(TaskReceipts.build(listOf(record), path(reported(before)), price = price).single().cost!!.writesEstimated)
    }

    @Test
    fun `the cache line calls Gemini's writes an estimate, never a reported count`() {
        val usage = TokenUsage(input = 10_000, output = 5, cacheRead = 3_000, cacheWrite = 6_000)
        assertEquals("warm · 30% read · about 6K written, estimated", SentView.cacheLine(usage, estimatedWrites = true))
        assertEquals("warm · 30% read · 6K written", SentView.cacheLine(usage))
        // Before 2027-01-12 nothing is estimated, and the line reads as it always did.
        assertEquals("warm · 30% read · 0 written", SentView.cacheLine(usage.copy(cacheWrite = 0), estimatedWrites = true))
        val model = GeminiChatModel(HttpClient(MockEngine { respond("") }), gemini, "fake-gemini-key")
        val request = ChatRequest("s", listOf(Message("u", "c", Role.USER, listOf(Part.Text("hi")), 0)), emptyList())
        val view = SentView.fromBody(ApiFormat.GEMINI, gemini.name, gemini.model, gemini.baseUrl, model.wireBody(request)!!, SecretScrubber(), reportedUsage = usage)
        assertTrue(view.writesEstimated)
        assertEquals("warm · 30% read · about 6K written, estimated", view.cache)
        val three = SentView.fromBody(ApiFormat.GEMINI, gemini.name, "gemini-3.8-flash", gemini.baseUrl, model.wireBody(request)!!, SecretScrubber(), reportedUsage = usage)
        assertFalse(three.writesEstimated)
    }

    @Test
    fun `a summary request is a one-off`() {
        val ask = Message("q", "c", Role.USER, emptyList(), 0)
        val summary = Compaction.request("s", emptyList(), emptyList(), "k", null, "Summarise.", ask)
        assertTrue(summary.oneOff)
        assertTrue(summary.cache, "it still reads the chat's cache")
    }
}
