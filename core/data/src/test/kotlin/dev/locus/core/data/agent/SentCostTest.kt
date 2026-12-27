package dev.locus.core.data.agent

import dev.locus.core.agent.SentView.Cost
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.TokenUsage
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The Cost row of "What was sent" (docs/design/cost.md): the price of the model that answered, or why there's none. */
class SentCostTest {
    private val openRouter = ProviderConfig("or", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "openrouter/auto")
    private val on = AppSettings(providers = listOf(openRouter), modelCatalog = true)
    private val catalog = ModelCatalogIndex.parseModelsDev(
        """{"openrouter":{"api":"https://openrouter.ai/api/v1","models":{"anthropic/claude-sonnet-5.5":{"cost":{"input":3,"output":15,"cache_read":0.3}}}}}""",
    )
    private val usage = TokenUsage(input = 100_000, output = 2_000, cacheRead = 90_000)
    private val routed = ReplyInfo("or", "anthropic/claude-sonnet-5.5", fallbackFrom = "openrouter/auto")

    @Test
    fun `a routed request costs what the model that answered costs`() {
        val cost = assertIs<Cost.Known>(sentCost(on, catalog, openRouter, routed, usage, at = 0))
        assertEquals(0.03 + 0.027 + 0.03, cost.usd, 1e-9)
    }

    @Test
    fun `a model the provider switched to without a listed price costs what the asked one does, roughly`() {
        val asked = openRouter.copy(model = "anthropic/claude-sonnet-5.5")
        val reply = ReplyInfo("or", "stealth/new-model-1", fallbackFrom = asked.model)
        val cost = assertIs<Cost.Known>(sentCost(on, catalog, asked, reply, usage.copy(askedModel = asked.model), at = 0))
        assertEquals(0.087, cost.usd, 1e-9)
        assertEquals(true, cost.rough)
    }

    @Test
    fun `what OpenRouter charged is the cost, with prices off or missing too`() {
        val charged = usage.copy(chargedUsd = 0.05)
        for ((settings, index) in listOf(on to catalog, on to null, on.copy(modelCatalog = false) to null)) {
            assertEquals(Cost.Known(0.05, charged = true), sentCost(settings, index, openRouter, routed, charged, at = 0))
        }
    }

    @Test
    fun `without a price it says why`() {
        assertEquals(Cost.PricesOff, sentCost(on.copy(modelCatalog = false), catalog, openRouter, routed, usage, at = 0))
        assertEquals(Cost.NotLoaded, sentCost(on, null, openRouter, routed, usage, at = 0))
        assertEquals(Cost.NoPrice("openrouter/auto"), sentCost(on, catalog, openRouter, ReplyInfo("or", "openrouter/auto"), usage, at = 0))
        assertEquals(Cost.NoPrice("openrouter/auto"), sentCost(on, catalog, openRouter, null, usage, at = 0))
    }
}
