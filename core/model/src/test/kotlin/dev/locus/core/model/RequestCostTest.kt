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
        val new = usage.copy(askedModel = "big", serviceTier = "flex", chargedUsd = 0.05)
        assertEquals(new, json.decodeFromString(TokenUsage.serializer(), json.encodeToString(TokenUsage.serializer(), new)))
    }

    @Test
    fun `another service tier makes it rough`() {
        assertEquals(RequestCost(2.0, rough = true), cost(usage.copy(serviceTier = "flex"), "big"))
    }
}
