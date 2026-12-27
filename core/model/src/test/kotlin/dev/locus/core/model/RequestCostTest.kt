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
    fun `another service tier makes it rough`() {
        assertEquals(RequestCost(2.0, rough = true), cost(usage.copy(serviceTier = "flex"), "big"))
    }
}
