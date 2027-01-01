package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.TokenUsage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Prices from models.dev's `cost` (US dollars per million tokens), for task budgets' cost estimate. */
class ModelPriceTest {
    private val sample = javaClass.getResource("/models-dev-sample.json")!!.readText()

    @Test
    fun `prices are read with their cache rates, and a missing or partial cost is unknown`() {
        val index = ModelCatalogIndex.parseModelsDev(sample)
        // Its `experimental.modes` list the prices of two other service tiers.
        val tiers = mapOf("priority" to ModelPrice(2.5, 20.0, 0.25), "flex" to ModelPrice(0.625, 5.0, 0.0625))
        assertEquals(ModelPrice(1.25, 10.0, 0.125, tierPrices = tiers), index.lookup("https://api.openai.com/v1", ApiFormat.OPENAI_CHAT, "gpt-5")?.price)
        val odd = ModelCatalogIndex.parseModelsDev(
            """{"x":{"models":{
              "free":{"cost":{"input":0,"output":0}},
              "half":{"cost":{"input":1}},
              "none":{},
              "long":{"cost":{"input":2,"output":12,"context_over_200k":{"input":4,"output":18}}}
            }}}""",
        ).providers.getValue("x").models
        assertEquals(ModelPrice(0.0, 0.0), odd.getValue("free").price)
        assertNull(odd.getValue("half").price)
        assertNull(odd.getValue("none").price)
        assertEquals(ModelPrice(4.0, 18.0), odd.getValue("long").price?.over200k)
    }

    @Test
    fun `cost charges fresh input, cache reads, cache writes and output at their own rates`() {
        val opus = ModelPrice(5.0, 25.0, cacheRead = 0.5, cacheWrite = 6.25)
        // input is the whole prompt: 100k fresh + 800k read + 100k written.
        val usage = TokenUsage(input = 1_000_000, output = 10_000, cacheRead = 800_000, cacheWrite = 100_000)
        assertEquals(0.5 + 0.4 + 0.625 + 0.25, opus.cost(usage), 1e-9)
        // No cache prices listed: cached tokens are charged as input (an upper bound, never an undercount).
        assertEquals(5.0 + 0.25, ModelPrice(5.0, 25.0).cost(usage), 1e-9)
        val tiered = ModelPrice(2.0, 12.0, over200k = ModelPrice(4.0, 18.0))
        assertEquals(0.2 + 0.012, tiered.cost(TokenUsage(100_000, 1_000)), 1e-9)
        assertEquals(1.0 + 0.018, tiered.cost(TokenUsage(250_000, 1_000)), 1e-9)
    }

    @Test
    fun `one-hour cache writes cost twice the input price`() {
        val opus = ModelPrice(4.0, 20.0, cacheRead = 0.2, cacheWrite = 5.0)
        // 100k written: 60k for 5 minutes at the listed write price, 40k for an hour at 2x input.
        val usage = TokenUsage(input = 100_000, output = 0, cacheWrite = 100_000, cacheWrite1h = 40_000)
        assertEquals(0.3 + 0.32, opus.cost(usage), 1e-9)
    }

    @Test
    fun `a cached catalogue from before prices is fetched again without its etag`() = runTest {
        val requests = mutableListOf<io.ktor.client.request.HttpRequestData>()
        val http = HttpClient(MockEngine { req -> requests += req; respond(sample, HttpStatusCode.OK, headersOf(HttpHeaders.ETag, "\"v2\"")) })
        val file = File(Files.createTempDirectory("catalog").toFile(), "models-dev.json")
        // As an older Locus wrote it: no version, no prices, checked a minute ago.
        file.writeText("""{"checkedAt":999940000,"etag":"\"v1\"","providers":{"openai":{"models":{"gpt-5":{"context":400000}}}}}""")
        val catalog = ModelCatalog(http, file, now = { 1_000_000_000L })
        assertNull(catalog.cached()?.lookup("https://api.openai.com/v1", ApiFormat.OPENAI_CHAT, "gpt-5")?.price)
        val fresh = catalog.get()
        assertEquals(1, requests.size)
        assertNull(requests.single().headers["If-None-Match"])
        assertNotNull(fresh?.lookup("https://api.openai.com/v1", ApiFormat.OPENAI_CHAT, "gpt-5")?.price)
        // Written with the current version: the next call within a day uses it without asking again.
        catalog.get()
        assertEquals(1, requests.size)
    }

    /**
     * models.dev's Claude input prices on 2026-12-27 for the ids Locus lists: Anthropic's own, and Bedrock's, which it
     * lists apart (a bare id at the regional price). It has no `anthropic.claude-haiku-4-5`, only the dated id.
     */
    private val claude = run {
        val own = mapOf(
            "claude-fable-5-2" to 8.0, "claude-fable-5-1" to 10.0, "claude-fable-5" to 10.0, "claude-opus-5-6" to 4.0, "claude-opus-5-5" to 4.0,
            "claude-opus-5" to 5.0, "claude-opus-4-8" to 5.0, "claude-opus-4-7" to 5.0, "claude-opus-4-6" to 5.0, "claude-sonnet-5-6" to 2.0,
            "claude-sonnet-5-5" to 2.0, "claude-sonnet-5" to 2.0, "claude-sonnet-4-6" to 3.0, "claude-haiku-5-5" to 0.1, "claude-haiku-4-5" to 1.0,
        )
        val onlyGlobal = setOf("claude-opus-5-6", "claude-sonnet-5-6", "claude-fable-5-2")
        fun entry(price: Double) = CatalogModel(price = ModelPrice(price, price * 5), deprecated = true)
        val bedrock = (own - "claude-haiku-4-5").map { (id, p) -> if (id in onlyGlobal) "global.anthropic.$id" to entry(p) else "anthropic.$id" to entry(p * 1.1) } +
            ("anthropic.claude-haiku-4-5-20251001-v1:0" to entry(1.1))
        ModelCatalogIndex(
            mapOf(
                "anthropic" to CatalogProvider(models = own.mapValues { entry(it.value) } + ("claude-opus-4-1" to entry(15.0))),
                "amazon-bedrock" to CatalogProvider(models = bedrock.toMap()),
                "google-vertex" to CatalogProvider(models = mapOf("claude-haiku-4-5@20251001" to entry(1.0))),
            ),
        ) to own
    }
    private val bedrock = AnthropicCloud.Bedrock("us-east-1").baseUrl

    private fun claudeAt(url: String, id: String) = claude.first.lookup(url, ApiFormat.ANTHROPIC_MESSAGES, id)

    @Test
    fun `every Bedrock and Vertex model Locus lists has its price`() {
        val own = claude.second
        for (id in AnthropicCloud.BEDROCK_MODELS) {
            val factor = if (id.startsWith("global.")) 1.0 else 1.1
            val price = assertNotNull(claudeAt(bedrock, id)?.price, id)
            assertEquals(own.getValue(AnthropicCloud.apiModel(id)) * factor, price.input, 1e-9, id)
            assertEquals(id == "anthropic.claude-haiku-4-5", price.rough, id)
        }
        for ((location, factor) in listOf("global" to 1.0, "eu" to 1.1, "us-east5" to 1.1)) {
            for (id in AnthropicCloud.VERTEX_MODELS) {
                val price = assertNotNull(claudeAt(AnthropicCloud.Vertex("my-project", location).baseUrl, id)?.price, id)
                assertEquals(own.getValue(AnthropicCloud.apiModel(id)) * factor, price.input, 1e-9, "$id in $location")
                assertEquals(location != "global", price.rough, "$id in $location")
            }
        }
    }

    @Test
    fun `an id the catalogue doesn't list is priced as its Claude model, roughly in a region`() {
        fun price(id: String, url: String = bedrock) = claudeAt(url, id)?.price?.let { it.input to it.rough }
        assertEquals(1.0 to false, price("global.anthropic.claude-haiku-4-5"))
        assertEquals(4.4 to true, price("eu.anthropic.claude-opus-5-6"))
        assertEquals(4.4 to true, price("arn:aws:bedrock:eu-west-1:123456789012:inference-profile/eu.anthropic.claude-opus-5-6"))
        assertEquals(4.0 to false, price("claude-opus-5-6@20261201", AnthropicCloud.Vertex("my-project", "global").baseUrl))
        // From before the regional premium.
        assertEquals(15.0 to false, price("us.anthropic.claude-opus-4-1"))
        // An application's profile names no model, and another host's id is not Bedrock's.
        assertNull(price("arn:aws:bedrock:eu-west-1:123456789012:application-inference-profile/abc123"))
        assertNull(price("anthropic.claude-haiku-4-5", "https://gateway.test/v1"))
        // Anthropic retiring a model says nothing about Bedrock.
        assertNull(claudeAt(bedrock, "global.anthropic.claude-haiku-4-5")?.deprecated)
    }

    @Test
    fun `a Claude model only a reseller lists has no price on Bedrock or Vertex`() {
        // As models.dev was on 2026-12-27: Anthropic's list had dropped Sonnet 4.5, and a reseller asked 10% more for it.
        val index = ModelCatalogIndex(
            mapOf(
                "anthropic" to CatalogProvider(models = mapOf("claude-opus-5-6" to CatalogModel(price = ModelPrice(4.0, 20.0)))),
                "aihubmix" to CatalogProvider(models = mapOf("claude-sonnet-4-5" to CatalogModel(vision = true, price = ModelPrice(3.3, 16.5)))),
                "amazon-bedrock" to CatalogProvider(models = mapOf("global.anthropic.claude-sonnet-4-5-20250929-v1:0" to CatalogModel(price = ModelPrice(3.0, 15.0)))),
            ),
        )
        fun entry(url: String, id: String) = index.lookup(url, ApiFormat.ANTHROPIC_MESSAGES, id)
        for (id in listOf("global.anthropic.claude-sonnet-4-5", "us.anthropic.claude-sonnet-4-5")) assertNull(entry(bedrock, id)?.price, id)
        for (location in listOf("global", "eu")) {
            val vertex = entry(AnthropicCloud.Vertex("my-project", location).baseUrl, "claude-sonnet-4-5")
            assertNull(vertex?.price, location)
            assertEquals(true, vertex?.vision, "what the model can do is the same everywhere")
        }
        // The platform's own listing still counts.
        assertEquals(3.0, entry(bedrock, "global.anthropic.claude-sonnet-4-5-20250929-v1:0")?.price?.input)
    }
}
