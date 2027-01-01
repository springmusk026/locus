package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud
import dev.locus.core.model.AzureEndpoint
import dev.locus.core.model.ModelRouter
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ServedModel
import dev.locus.core.model.TokenUsage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * What a reply says about how it was served, for its price (docs/design/cost.md): the model that answered and the
 * service tier. One per request; the last value a stream carried counts.
 */
internal class ReplyBilling(private val config: ProviderConfig) {
    private var answered: String? = null
    private var tier: String? = null
    private var pictures = false

    /** A chunk's `model` and `service_tier` (`modelVersion` and `usageMetadata.serviceTier` on Gemini), null when it has none. */
    fun seen(model: String?, serviceTier: String?) {
        model?.takeIf { it.isNotBlank() }?.let { answered = it }
        serviceTier?.takeIf { it.isNotBlank() }?.let { tier = it.trim().lowercase() }
    }

    /** A picture came, which may cost more than the same number of text tokens. */
    fun picture() {
        pictures = true
    }

    /**
     * The model that answered when it isn't the one asked for, or when a router chose it. On Azure the request names
     * the user's deployment, on Bedrock and Vertex the platform's own id, and a server on the user's network names the
     * file it loaded: none is another model.
     */
    val servedModel: String?
        get() = when {
            ModelRouter.isRouter(config.model) -> ModelRouter.chosen(config.model, answered)
            AzureEndpoint.isAzure(config.baseUrl) || AnthropicCloud.parse(config.baseUrl) != null || ModelCatalogIndex.isLocalUrl(config.baseUrl) -> null
            else -> ServedModel.other(config.model, answered)
        }

    /**
     * [usage] with what its price needs besides the counts, and the charge [reported] (the reply's `usage` object) names.
     * A router has no price of its own to fall back on.
     */
    fun mark(usage: TokenUsage, reported: JsonObject): TokenUsage = usage.copy(
        askedModel = config.model.trim().takeIf { servedModel != null && !ModelRouter.isRouter(it) },
        serviceTier = tier?.takeIf { it !in STANDARD }?.take(MAX_TIER),
        chargedUsd = charge(reported),
        // Pictures without a count: none reported, or none split from the text.
        imageOutput = usage.imageOutput ?: 0.takeIf { pictures },
    )

    /**
     * OpenRouter's `usage.cost`, "The total amount charged to your account", in credits, whose "base currency is US
     * dollars"; every reply has it, nothing asks for it (https://openrouter.ai/docs/guides/administration/usage-accounting and
     * https://openrouter.ai/docs/faq, read 2026-12-27). Only from OpenRouter's own host: elsewhere a field called `cost` can mean
     * anything. Not with the user's own provider key (`is_byok`): that provider bills the tokens itself, and the
     * number holds only OpenRouter's fee.
     */
    private fun charge(usage: JsonObject): Double? =
        (usage["cost"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }
            ?.takeIf { openRouter && (usage["is_byok"] as? JsonPrimitive)?.booleanOrNull != true }

    private val openRouter: Boolean
        get() = runCatching { java.net.URI(config.baseUrl.trim()) }.getOrNull()?.let { uri ->
            val host = uri.host.orEmpty().lowercase()
            uri.scheme.equals("https", ignoreCase = true) && (host == OPENROUTER || host.endsWith(".$OPENROUTER"))
        } == true

    private companion object {
        /**
         * The tiers list prices are for: OpenAI's `default` (https://developers.openai.com/api/docs/guides/priority-processing),
         * Gemini's `standard` and `unspecified` (https://aistudio.google.com/api-reference/generate-content/generate-content) and
         * Groq's `on_demand` (https://console.groq.com/docs/service-tiers), read 2026-12-27. `auto` says nothing about the tier used.
         */
        val STANDARD = setOf("default", "standard", "unspecified", "service_tier_unspecified", "on_demand", "auto")
        const val MAX_TIER = 40
        const val OPENROUTER = "openrouter.ai"
    }
}
