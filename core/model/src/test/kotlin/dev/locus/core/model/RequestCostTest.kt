package dev.locus.core.model

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which price a request is counted at, and when the figure is rough (docs/design/cost.md). */
class RequestCostTest {
    private val prices = mapOf("big" to ModelPrice(10.0, 100.0), "small" to ModelPrice(1.0, 10.0))
    private val usage = TokenUsage(input = 100_000, output = 10_000)

    private fun cost(usage: TokenUsage, model: String?) = RequestCost.of(usage, model) { prices[it] }

    @Test
    fun `the model that answered sets the price`() {
        assertEquals(RequestCost(2.0), cost(usage, "big"))
        assertEquals(RequestCost(0.2), cost(usage.copy(askedModel = "big"), "small"))
    }

    @Test
    fun `without a price for it, the asked model's stands in and the cost is rough`() {
        assertEquals(RequestCost(2.0, rough = true), cost(usage.copy(askedModel = "big"), "unlisted"))
        assertNull(cost(usage.copy(askedModel = "unlisted-too"), "unlisted"))
        assertNull(cost(usage, "unlisted"))
    }

    @Test
    fun `what was charged wins over every estimate, and needs no price`() {
        val charged = RequestCost(0.05, charged = true)
        assertEquals(charged, cost(usage.copy(chargedUsd = 0.05, serviceTier = "flex"), "big"))
        assertEquals(charged, cost(usage.copy(chargedUsd = 0.05), "unlisted"))
        assertEquals(RequestCost(0.0, charged = true), cost(usage.copy(chargedUsd = 0.0), "big"))
    }

    @Test
    fun `usage stored before these fields decodes, and new fields are only written when set`() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val old = """{"input":100000,"output":10000}"""
        assertEquals(usage, json.decodeFromString(TokenUsage.serializer(), old))
        assertEquals(old, json.encodeToString(TokenUsage.serializer(), usage))
        val new = usage.copy(askedModel = "big", serviceTier = "flex", chargedUsd = 0.05, imageOutput = 0)
        assertEquals(new, json.decodeFromString(TokenUsage.serializer(), json.encodeToString(TokenUsage.serializer(), new)))
    }

    @Test
    fun `a service tier without a price of its own makes it rough, and a floor when it's a dearer one`() {
        assertEquals(RequestCost(2.0, rough = true), cost(usage.copy(serviceTier = "flex"), "big"))
        assertEquals(RequestCost(2.0, rough = true), cost(usage.copy(serviceTier = "commitment"), "big"))
        for (tier in listOf("priority", "fast", "ultrafast")) assertEquals(RequestCost(2.0, rough = true, atLeast = true), cost(usage.copy(serviceTier = tier), "big"), tier)
    }

    @Test
    fun `a service tier with a listed price is counted at it, up to the first price step`() {
        val stepped = ModelPrice(10.0, 100.0, tiers = listOf(PriceTier(200_000, ModelPrice(20.0, 150.0))), tierPrices = mapOf("flex" to ModelPrice(5.0, 50.0), "priority" to ModelPrice(20.0, 200.0)))
        fun tier(name: String, input: Int = 100_000) = RequestCost.of(usage.copy(input = input, serviceTier = name), "big") { stepped }
        assertEquals(RequestCost(1.0), tier("flex"))
        assertEquals(RequestCost(4.0), tier("priority"))
        assertEquals(tier("priority"), tier("fast"), "two names of one tier")
        // Tiers are listed without steps: half the long prompt's price, and rough as it's worked out.
        assertEquals(RequestCost(3.75, rough = true), tier("flex", input = 300_000))
        // The price of another model stands in: still rough.
        assertEquals(RequestCost(1.0, rough = true), RequestCost.of(usage.copy(askedModel = "big", serviceTier = "flex"), "unlisted") { stepped.takeIf { _ -> it == "big" } })
    }

    @Test
    fun `pictures have their own price, and without it or a count the cost is a floor`() {
        val painter = ModelPrice(1.0, 10.0, imageOutput = 40.0)
        fun cost(tokens: Int?, price: ModelPrice = painter) = RequestCost.of(usage.copy(imageOutput = tokens), "painter") { price }!!
        // $0.10 of input, 2,000 tokens of text at $10 and 8,000 of pictures at $40 per million.
        assertEquals(0.1 + 0.02 + 0.32, cost(8_000).usd, 1e-9)
        assertEquals(false, cost(8_000).atLeast)
        assertEquals(RequestCost(0.2), cost(null))
        // No count of the pictures' tokens, or no price for them: counted as text, and said to be a floor.
        assertEquals(RequestCost(0.2, atLeast = true), cost(0))
        assertEquals(RequestCost(0.2, atLeast = true), cost(8_000, ModelPrice(1.0, 10.0)))
        // A free model, and a charge, are what they are.
        assertEquals(RequestCost(0.0), cost(0, ModelPrice(0.0, 0.0)))
        assertEquals(RequestCost(0.5, charged = true), RequestCost.of(usage.copy(imageOutput = 0, chargedUsd = 0.5), "painter") { painter })
        // Above a price step the pictures keep their price; a factor changes it with the rest.
        assertEquals(40.0, painter.copy(tiers = listOf(PriceTier(50_000, ModelPrice(2.0, 20.0)))).cost(TokenUsage(60_000, 1_000_000, imageOutput = 1_000_000)) - 0.12, 1e-9)
        assertEquals(80.0, painter.times(2.0).imageOutput)
    }

    @Test
    fun `sound has its own price, and what can't be priced at it makes a floor`() {
        val listener = ModelPrice(1.0, 10.0, cacheRead = 0.1, inputAudio = 4.0)
        fun cost(sound: Int?, cached: Int = 0, price: ModelPrice = listener) =
            RequestCost.of(TokenUsage(100_000, 0, cacheRead = cached, audioInput = sound), "listener") { price }!!
        // 60,000 tokens of sound at $4 and 40,000 of text at $1 per million.
        assertEquals(0.24 + 0.04, cost(60_000).usd, 1e-9)
        assertEquals(false, cost(60_000).atLeast)
        assertEquals(RequestCost(0.1), cost(null))
        // Sent, and no number for it: counted as other input, and said to be a floor.
        assertEquals(RequestCost(0.1, atLeast = true), cost(0))
        // Read from the cache: the price of cached sound isn't listed.
        assertEquals(0.009 + 0.01, cost(60_000, cached = 90_000).usd, 1e-9)
        assertEquals(true, cost(60_000, cached = 90_000).atLeast)
        // Sound at the price of other input, or none of its own known, changes nothing.
        assertEquals(RequestCost(0.1), cost(0, price = ModelPrice(1.0, 10.0)))
        assertEquals(RequestCost(0.1), cost(60_000, price = ModelPrice(1.0, 10.0, inputAudio = 1.0)))
        // A tier listed without its price for sound is rough.
        val tiered = listener.copy(tierPrices = mapOf("flex" to ModelPrice(0.5, 5.0)))
        assertEquals(RequestCost(0.05, rough = true), RequestCost.of(TokenUsage(100_000, 0, audioInput = 60_000, serviceTier = "flex"), "listener") { tiered })
    }
}
