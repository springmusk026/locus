package dev.locus.core.llm

import dev.locus.core.model.AnthropicCloud

/**
 * Claude on Bedrock and Vertex in the catalogue (docs/design/anthropic-cloud.md, "Prices"): models whose platform id it
 * doesn't list, and what a regional address adds.
 *
 * "Regional and multi-region endpoints include a 10 percent premium over global endpoints", from the Claude 4.5 models on
 * (https://platform.claude.com/docs/en/about-claude/pricing, read 2026-12-27).
 */
internal object CloudPrices {
    private const val REGIONAL = 1.1

    /** Claude API ids, without a date, of the models from before 4.5, which cost the same at every address. */
    private val ONE_PRICE = Regex("^claude-(3-.+|(opus|sonnet)-4(-[01])?)$")

    /**
     * The entry of platform model [id] on [cloud]: [find]'s for that id, else for its Claude API id. A price that is the
     * global one gets the premium when the request goes to a region, and is then rough: worked out, not listed. The
     * catalogue's Bedrock ids (`us.anthropic.…`) have their own prices, premium included, so those stay as listed.
     */
    fun lookup(cloud: AnthropicCloud, id: String, find: (String) -> CatalogModel?): CatalogModel? {
        val listed = find(id)
        // The maker's retirement date isn't the platform's: Bedrock and Vertex keep some models longer.
        val model = listed ?: find(AnthropicCloud.apiModel(id))?.copy(deprecated = null) ?: return null
        val ownPrice = listed != null && cloud is AnthropicCloud.Bedrock && "anthropic." in id
        val premium = !ownPrice && regional(cloud, id) && !ONE_PRICE.matches(AnthropicCloud.apiModel(id))
        return if (premium) model.copy(price = model.price?.times(REGIONAL, rough = true)) else model
    }

    /** Whether a request for [id] stays in a region or a group of them: on Bedrock the id says so, on Vertex the address. */
    private fun regional(cloud: AnthropicCloud, id: String): Boolean = when (cloud) {
        is AnthropicCloud.Bedrock -> !id.substringAfterLast('/').startsWith("global.")
        is AnthropicCloud.Vertex -> cloud.location != AnthropicCloud.VERTEX_DEFAULT_LOCATION
    }
}
