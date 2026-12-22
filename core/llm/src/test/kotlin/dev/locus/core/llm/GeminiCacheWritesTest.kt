package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.GEMINI_BASE_URL
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.PriceTier
import dev.locus.core.model.TokenUsage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Gemini 4's cache writes from 2027-01-12 (#784): the estimate of one request and the price the catalogue gives,
 * each on both sides of the date by a fixed clock.
 */
class GeminiCacheWritesTest {
    private val before = GeminiCacheWrites.BILLED_FROM_MS - 1
    private val after = GeminiCacheWrites.BILLED_FROM_MS
    private val writes = GeminiCacheWrites { after }

    @Test
    fun `the date is the start of 2027-01-12 in UTC`() {
        assertEquals(java.time.Instant.parse("2027-01-12T00:00:00Z").toEpochMilli(), GeminiCacheWrites.BILLED_FROM_MS)
    }

    @Test
    fun `a Gemini 4 request writes its prompt less the cached part and the last 2,050 tokens, from the date on`() {
        assertEquals(10_000 - 3_000 - 2_050, writes.estimate("gemini-4-neon", 10_000, 3_000, writesOff = false, at = after))
        assertEquals(10_000 - 2_050, writes.estimate("models/gemini-4-neon", 10_000, 0, writesOff = false, at = after))
        assertEquals(0, writes.estimate("gemini-4-neon", 10_000, 3_000, writesOff = false, at = before), "nothing is billed before the date")
        // Never below 0: a prompt that is mostly cached writes nothing.
        assertEquals(0, writes.estimate("gemini-4-neon", 10_000, 9_000, writesOff = false, at = after))
    }

    @Test
    fun `a prompt under 4,096 tokens isn't cached at all`() {
        assertEquals(0, writes.estimate("gemini-4-neon", 4_095, 0, writesOff = false, at = after))
        assertEquals(4_096 - 2_050, writes.estimate("gemini-4-neon", 4_096, 0, writesOff = false, at = after))
    }

    @Test
    fun `only Gemini 4 models count, gemini-helium included, and a request that turned writes off writes nothing`() {
        assertEquals(10_000 - 2_050, writes.estimate("gemini-helium", 10_000, 0, writesOff = false, at = after))
        assertEquals(10_000 - 2_050, writes.estimate("gemini-4.1-pro", 10_000, 0, writesOff = false, at = after))
        listOf("gemini-3.8-flash", "gemini-3-pro-preview", "gemini-2.5-flash-lite", "gemini-40-x", "google/gemini-4-neon", "claude-opus-5-5").forEach { m ->
            assertEquals(0, writes.estimate(m, 10_000, 0, writesOff = false, at = after), m)
        }
        assertEquals(0, writes.estimate("gemini-4-neon", 10_000, 0, writesOff = true, at = after))
    }

    @Test
    fun `the usage gets the estimate as its cache writes, at the time the request was made`() {
        val usage = TokenUsage(input = 10_000, output = 50, cacheRead = 3_000)
        assertEquals(usage.copy(cacheWrite = 4_950), writes.withEstimate(usage, "gemini-4-neon", writesOff = false, at = after))
        assertEquals(usage, writes.withEstimate(usage, "gemini-4-neon", writesOff = false, at = before))
        assertEquals(after, writes.now())
    }

    @Test
    fun `on Chat Completions only Gemini's own endpoint is estimated, and a count it reports wins`() {
        val usage = TokenUsage(input = 10_000, output = 50)
        val none = JsonObject(emptyMap())
        val reported = LlmJson.parseToJsonElement("""{"prompt_tokens_details":{"cache_write_tokens":7}}""") as JsonObject
        val compat = "https://generativelanguage.googleapis.com/v1beta/openai"
        assertEquals(7_950, writes.forCompatible(usage, none, compat, "gemini-4-neon", after).cacheWrite)
        assertEquals(0, writes.forCompatible(usage, none, compat, "gemini-4-neon", before).cacheWrite)
        assertEquals(usage.copy(cacheWrite = 7), writes.forCompatible(usage.copy(cacheWrite = 7), reported, compat, "gemini-4-neon", after))
        // OpenRouter and other hosts are left as they reported.
        assertEquals(usage, writes.forCompatible(usage, none, "https://openrouter.ai/api/v1", "google/gemini-4-neon", after))
        assertEquals(usage, writes.forCompatible(usage, none, "https://openrouter.ai/api/v1", "gemini-4-neon", after))
        assertEquals(usage, writes.forCompatible(usage, none, compat, "gemini-3.8-flash", after))
    }

    @Test
    fun `stored rows are marked estimated by format, model and host`() {
        assertTrue(GeminiCacheWrites.estimated(ApiFormat.GEMINI, "gemini-4-neon"))
        assertTrue(GeminiCacheWrites.estimated(ApiFormat.OPENAI_CHAT, "gemini-4-neon", "https://generativelanguage.googleapis.com/v1beta/openai"))
        assertTrue(GeminiCacheWrites.estimated(null, "gemini-helium"))
        assertFalse(GeminiCacheWrites.estimated(ApiFormat.OPENAI_CHAT, "gemini-4-neon", "https://openrouter.ai/api/v1"))
        assertFalse(GeminiCacheWrites.estimated(ApiFormat.OPENAI_CHAT, "google/gemini-4-neon"))
        assertFalse(GeminiCacheWrites.estimated(ApiFormat.GEMINI, "gemini-3.8-flash"))
        assertFalse(GeminiCacheWrites.estimated(ApiFormat.ANTHROPIC_MESSAGES, "gemini-4-neon"))
    }

    private val catalogue = """{
        "google":{"models":{
            "gemini-4-neon":{"cost":{"input":2,"output":12,"cache_read":0.1,"tiers":[{"tier":{"type":"context","size":200000},"input":4,"output":18,"cache_read":0.2}]}},
            "gemini-4-carbon":{"cost":{"input":1,"output":6,"cache_read":0.05,"cache_write":1.5}},
            "gemini-3.8-flash":{"cost":{"input":0.3,"output":2.5,"cache_read":0.03}}}},
        "openrouter":{"api":"https://openrouter.ai/api/v1","models":{"google/gemini-4-neon":{"cost":{"input":2,"output":12}}}}
    }"""

    private fun index(at: Long): ModelCatalogIndex = ModelCatalogIndex(ModelCatalogIndex.parseModelsDev(catalogue).providers, now = { at })

    @Test
    fun `from the date a Gemini 4 write on the Gemini API costs 1_25x input at every step, before it is unchanged`() {
        val price = index(after).lookup(GEMINI_BASE_URL, ApiFormat.GEMINI, "gemini-4-neon")!!.price!!
        assertEquals(2.5, price.cacheWrite)
        assertEquals(5.0, price.tiers.single().price.cacheWrite)
        assertEquals(price, index(after).lookup("https://generativelanguage.googleapis.com/v1beta/openai", ApiFormat.OPENAI_CHAT, "gemini-4-neon")!!.price)
        assertNull(index(before).lookup(GEMINI_BASE_URL, ApiFormat.GEMINI, "gemini-4-neon")!!.price!!.cacheWrite)
        // So a request of 10,000 written tokens costs the 0.25x more only from the date on.
        val usage = TokenUsage(input = 12_050, output = 0, cacheWrite = 10_000)
        assertEquals((2_050 * 2.0 + 10_000 * 2.5) / 1e6, price.cost(usage), 1e-12)
        assertEquals((12_050 * 2.0) / 1e6, index(before).lookup(GEMINI_BASE_URL, ApiFormat.GEMINI, "gemini-4-neon")!!.price!!.cost(usage), 1e-12)
    }

    @Test
    fun `a listed write price, Gemini 3, OpenRouter and the older over-200K prices are handled as models_dev says`() {
        val at = index(after)
        assertEquals(1.5, at.lookup(GEMINI_BASE_URL, ApiFormat.GEMINI, "gemini-4-carbon")!!.price!!.cacheWrite, "models.dev's own price wins")
        assertNull(at.lookup(GEMINI_BASE_URL, ApiFormat.GEMINI, "gemini-3.8-flash")!!.price!!.cacheWrite)
        assertNull(at.lookup("https://openrouter.ai/api/v1", ApiFormat.OPENAI_CHAT, "google/gemini-4-neon")!!.price!!.cacheWrite)
        val old = CatalogModel(price = ModelPrice(2.0, 12.0, over200k = ModelPrice(4.0, 18.0), tiers = emptyList()))
        val priced = GeminiCacheWrites.priced(old, GEMINI_BASE_URL, "gemini-4-neon", after)
        assertEquals(5.0, priced.price!!.over200k!!.cacheWrite)
        assertSame(old, GeminiCacheWrites.priced(old, GEMINI_BASE_URL, "gemini-4-neon", before))
        val tiered = CatalogModel(price = ModelPrice(2.0, 12.0, tiers = listOf(PriceTier(200_000, ModelPrice(4.0, 18.0, cacheWrite = 4.4)))))
        assertEquals(4.4, GeminiCacheWrites.priced(tiered, GEMINI_BASE_URL, "gemini-4-neon", after).price!!.tiers.single().price.cacheWrite, "a step's listed price wins")
    }

    @Test
    fun `the catalogue keeps one index whose prices follow its clock`() = runTest {
        var clock = before
        val http = HttpClient(MockEngine { respond(catalogue, HttpStatusCode.OK) })
        val file = java.io.File(java.nio.file.Files.createTempDirectory("catalog").toFile(), "models-dev.json")
        val catalog = ModelCatalog(http, file, now = { clock }, maxAge = Long.MAX_VALUE)
        val first = catalog.get()!!
        assertNull(first.lookup(GEMINI_BASE_URL, ApiFormat.GEMINI, "gemini-4-neon")!!.price!!.cacheWrite)
        clock = after
        assertSame(first, catalog.get(), "no new index per call")
        assertEquals(2.5, first.lookup(GEMINI_BASE_URL, ApiFormat.GEMINI, "gemini-4-neon")!!.price!!.cacheWrite)
    }
}
