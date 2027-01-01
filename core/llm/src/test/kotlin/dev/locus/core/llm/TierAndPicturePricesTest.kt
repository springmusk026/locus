package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelPrice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Prices beside the standard one for text (docs/design/cost.md): other service tiers from models.dev, and Google's for pictures. */
class TierAndPicturePricesTest {
    private val index = ModelCatalogIndex.parseModelsDev(
        """{
          "openai":{"api":"https://api.openai.com/v1","models":{"gpt-x":{"cost":{"input":5,"output":30,"cache_read":0.5},"experimental":{"modes":{
            "fast":{"cost":{"input":12.5,"output":75,"cache_read":1.25},"provider":{"body":{"service_tier":"priority"}}},
            "flex":{"cost":{"input":2.5,"output":15},"provider":{"body":{"service_tier":"flex"}}},
            "ultrafast":{"provider":{"body":{"service_tier":"ultrafast"}}},
            "pro":{"cost":{"input":1,"output":1},"provider":{"body":{"reasoning":{"mode":"pro"}}}},
            "odd":7}}}}},
          "anthropic":{"models":{"claude-x":{"cost":{"input":4,"output":20},"experimental":{"modes":{"fast":{"cost":{"input":8,"output":40},"provider":{"body":{"speed":"fast"}}}}}}}},
          "google":{"models":{
            "gemini-3.1-flash-image":{"cost":{"input":0.5,"output":3}},
            "gemini-3.1-flash-image-preview":{"cost":{"input":0.5,"output":3}},
            "gemini-3.6-flash":{"cost":{"input":0.5,"output":3}},
            "gemini-3-pro-image":{}}}
        }""",
    )

    private fun price(url: String, format: ApiFormat, model: String): ModelPrice? = index.lookup(url, format, model)?.price

    @Test
    fun `a mode's price is kept under the tier a reply names, and one without a tier or a price isn't`() {
        val openAi = price("https://api.openai.com/v1", ApiFormat.OPENAI_RESPONSES, "gpt-x")!!
        assertEquals(ModelPrice(5.0, 30.0, 0.5), openAi.copy(tierPrices = emptyMap()))
        assertEquals(mapOf("priority" to ModelPrice(12.5, 75.0, 1.25), "flex" to ModelPrice(2.5, 15.0)), openAi.tierPrices)
        val claude = price("https://api.anthropic.com", ApiFormat.ANTHROPIC_MESSAGES, "claude-x")!!
        assertEquals(mapOf("fast" to ModelPrice(8.0, 40.0)), claude.tierPrices)
    }

    @Test
    fun `Google's image models have a price for pictures on the Gemini API only`() {
        val google = "https://generativelanguage.googleapis.com/v1beta"
        for (model in listOf("gemini-3.1-flash-image", "models/gemini-3.1-flash-image", "gemini-3.1-flash-image-preview")) {
            assertEquals(ModelPrice(0.5, 3.0, imageOutput = 60.0), price(google, ApiFormat.GEMINI, model), model)
        }
        assertNull(price(google, ApiFormat.GEMINI, "gemini-3.6-flash")!!.imageOutput)
        assertNull(price(google, ApiFormat.GEMINI, "gemini-3-pro-image"), "no listed price at all")
        assertNull(price("https://gateway.test/v1", ApiFormat.GEMINI, "gemini-3.1-flash-image")!!.imageOutput)
    }
}
