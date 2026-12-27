package dev.locus.core.llm

import dev.locus.core.model.AzureEndpoint
import dev.locus.core.model.ModelRouter
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ServedModel
import dev.locus.core.model.TokenUsage

/**
 * What a reply says about how it was served, for its price (docs/design/cost.md): the model that answered and the
 * service tier. One per request; the last value a stream carried counts.
 */
internal class ReplyBilling(private val config: ProviderConfig) {
    private var answered: String? = null
    private var tier: String? = null

    /** A chunk's `model` and `service_tier` (`modelVersion` and `usageMetadata.serviceTier` on Gemini), null when it has none. */
    fun seen(model: String?, serviceTier: String?) {
        model?.takeIf { it.isNotBlank() }?.let { answered = it }
        serviceTier?.takeIf { it.isNotBlank() }?.let { tier = it.trim().lowercase() }
    }

    /**
     * The model that answered when it isn't the one asked for, or when a router chose it. On Azure the request names
     * the user's deployment, and a server on the user's network names the file it loaded: neither is another model.
     */
    val servedModel: String?
        get() = when {
            ModelRouter.isRouter(config.model) -> ModelRouter.chosen(config.model, answered)
            AzureEndpoint.isAzure(config.baseUrl) || ModelCatalogIndex.isLocalUrl(config.baseUrl) -> null
            else -> ServedModel.other(config.model, answered)
        }

    /** [usage] with what its price needs besides the counts. A router has no price of its own to fall back on. */
    fun mark(usage: TokenUsage): TokenUsage = usage.copy(
        askedModel = config.model.trim().takeIf { servedModel != null && !ModelRouter.isRouter(it) },
        serviceTier = tier?.takeIf { it !in STANDARD }?.take(MAX_TIER),
    )

    private companion object {
        /**
         * The tiers list prices are for: OpenAI's `default` (https://developers.openai.com/api/docs/guides/priority-processing),
         * Gemini's `standard` and `unspecified` (https://aistudio.google.com/api-reference/generate-content/generate-content) and
         * Groq's `on_demand` (https://console.groq.com/docs/service-tiers), read 2026-12-27. `auto` says nothing about the tier used.
         */
        val STANDARD = setOf("default", "standard", "unspecified", "service_tier_unspecified", "on_demand", "auto")
        const val MAX_TIER = 40
    }
}
