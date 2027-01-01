package dev.locus.core.model

/**
 * What one request cost, as every screen and budget counts it (docs/design/cost.md, "What a request costs").
 * [rough]: priced, but maybe not at the rates the request ran at: a service tier's with no listed price, the asked model's because the
 * one that answered has no listed price, or a price that is itself only close ([ModelPrice.rough]). [charged]: not an estimate, but what the provider said it charged.
 * [atLeast]: it cost more than [usd], because the price of a part isn't known: pictures ([ModelPrice.missesPictures]),
 * sound ([ModelPrice.missesSound]), or a dearer tier.
 */
data class RequestCost(val usd: Double, val rough: Boolean = false, val charged: Boolean = false, val atLeast: Boolean = false) {
    companion object {
        /** Tiers that cost more than the standard one: OpenAI's and Google's `priority`, OpenAI's `ultrafast`, Claude's fast mode. */
        private val DEARER_TIERS = setOf("priority", "ultrafast", "fast")

        /** What [usage] was charged, else its cost when [model] answered, at the prices [price] knows; null when it knows none. */
        inline fun of(usage: TokenUsage, model: String?, price: (model: String?) -> ModelPrice?): RequestCost? {
            usage.chargedUsd?.let { return RequestCost(it, charged = true) }
            val own = price(model)
            return (own ?: usage.askedModel?.let { price(it) })?.let { listed(usage, it, standIn = own == null) }
        }

        /** [usage] at [price], on the tier it ran on; [standIn]: it's the price of another model than the one that answered. */
        fun listed(usage: TokenUsage, price: ModelPrice, standIn: Boolean): RequestCost {
            val onTier = price.onTier(usage)
            val used = onTier ?: price
            val otherTier = usage.serviceTier != null && onTier == null
            // A tier listed without its price for sound: the sound is counted as other input there.
            val soundUnlisted = used.inputAudio == null && price.missesSound(usage.copy(audioInput = usage.audioInput?.let { 0 }))
            return RequestCost(
                used.cost(usage), rough = standIn || otherTier || used.rough || soundUnlisted,
                atLeast = used.missesPictures(usage) || used.missesSound(usage) || otherTier && usage.serviceTier in DEARER_TIERS,
            )
        }

        /**
         * When a request stored at [storedAt] was sent, [totalMs] earlier: the time it is priced at, as a price can depend
         * on it. Without a stored duration (a failed attempt, an old reply) it's when it was stored.
         */
        fun sentAt(storedAt: Long, totalMs: Long?): Long = storedAt - (totalMs ?: 0L).coerceAtLeast(0L)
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
