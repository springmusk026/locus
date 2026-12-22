package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelPrice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The automatic helper on OpenAI's GPT-6 line (#781): Luna, never its healthcare variant or a retiring model. */
class HelperLunaTest {
    private fun m(input: Double, output: Double, released: String) =
        CatalogModel(context = 400_000, tools = true, price = ModelPrice(input, output), released = released)

    private val openAi = "https://api.openai.com/v1"

    private fun catalog(vararg extra: Pair<String, CatalogModel>) = ModelCatalogIndex(
        mapOf(
            "openai" to CatalogProvider(
                models = mapOf(
                    "gpt-6.3-astra" to m(5.0, 30.0, "2026-12-01"),
                    "gpt-6.2-sol" to m(2.5, 15.0, "2026-10-15"),
                    // https://developers.openai.com/api/docs/pricing, read 2026-12-22.
                    "gpt-6-luna" to m(0.10, 0.50, "2026-09-22"),
                    "gpt-5.4-mini" to m(0.75, 4.50, "2026-03-17"),
                    // Newer than gpt-6-luna at the same price: newest-first alone would pick it.
                    "gpt-6-luna-healthcare" to m(0.10, 0.50, "2026-12-11"),
                    *extra,
                ),
            ),
        ),
    )

    private fun pick(model: String, index: ModelCatalogIndex = catalog(), baseUrl: String = openAi) =
        HelperModelChoice.automatic(ApiFormat.OPENAI_RESPONSES, baseUrl, model, index)

    @Test
    fun `an Astra or Sol chat gets GPT-6 Luna, not the healthcare model`() {
        assertEquals("gpt-6-luna", pick("gpt-6.3-astra"))
        assertEquals("gpt-6-luna", pick("gpt-6.2-sol"))
    }

    @Test
    fun `a retiring or retired model is never picked`() {
        // Release dates made newer than Luna's so that only the retirement table keeps them out:
        // gpt-4.1-mini retires on 2027-01-14 and gpt-5-mini was switched off on 2026-12-11.
        val index = catalog("gpt-4.1-mini" to m(0.05, 0.30, "2026-12-20"), "gpt-5-mini" to m(0.05, 0.30, "2026-12-21"))
        assertEquals("gpt-6-luna", pick("gpt-6.2-sol", index))
        // Elsewhere OpenAI's dates don't apply: a reseller's copy of the same id is still a candidate.
        val reseller = ModelCatalogIndex(mapOf("openrouter" to CatalogProvider(models = index.providers.getValue("openai").models.mapKeys { "openai/${it.key}" })))
        assertEquals("openai/gpt-5-mini", pick("openai/gpt-6.2-sol", reseller, "https://openrouter.ai/api/v1"))
    }

    @Test
    fun `a Luna chat is already cheap`() {
        assertTrue(HelperModelChoice.isCheapTier("gpt-6-luna"))
        assertNull(pick("gpt-6-luna"))
    }
}
