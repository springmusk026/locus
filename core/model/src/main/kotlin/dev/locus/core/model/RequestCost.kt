package dev.locus.core.model

/**
 * What one request cost, as every screen and budget counts it (docs/design/cost.md, "What a request costs").
 * [rough]: priced, but not at the rates the request ran at: another service tier's, or the asked model's because the
 * one that answered has no listed price.
 */
data class RequestCost(val usd: Double, val rough: Boolean = false) {
    companion object {
        /** [usage]'s cost when [model] answered, at the prices [price] knows; null when it knows none. */
        inline fun of(usage: TokenUsage, model: String?, price: (model: String?) -> ModelPrice?): RequestCost? {
            val own = price(model)
            val used = own ?: usage.askedModel?.let { price(it) } ?: return null
            return RequestCost(used.cost(usage), rough = own == null || usage.serviceTier != null)
        }
    }
}
