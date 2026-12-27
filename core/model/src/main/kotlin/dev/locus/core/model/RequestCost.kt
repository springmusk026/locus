package dev.locus.core.model

/**
 * What one request cost, as every screen and budget counts it (docs/design/cost.md, "What a request costs").
 * [rough]: priced, but not at the rates the request ran at: another service tier's, or the asked model's because the
 * one that answered has no listed price. [charged]: not an estimate, but what the provider said it charged.
 */
data class RequestCost(val usd: Double, val rough: Boolean = false, val charged: Boolean = false) {
    companion object {
        /** What [usage] was charged, else its cost when [model] answered, at the prices [price] knows; null when it knows none. */
        inline fun of(usage: TokenUsage, model: String?, price: (model: String?) -> ModelPrice?): RequestCost? {
            usage.chargedUsd?.let { return RequestCost(it, charged = true) }
            val own = price(model)
            return (own ?: usage.askedModel?.let { price(it) })?.let { RequestCost(it.cost(usage), rough = own == null || usage.serviceTier != null) }
        }
    }
}

/** How much of a sum is what providers said they charged ([RequestCost.charged]); the rest is estimated. */
enum class ChargedPart {
    NONE,
    SOME,
    ALL,
    ;

    companion object {
        /** [charged] of [requests] requests were. */
        fun of(charged: Int, requests: Int): ChargedPart = if (charged == 0) NONE else if (charged < requests) SOME else ALL
    }
}
