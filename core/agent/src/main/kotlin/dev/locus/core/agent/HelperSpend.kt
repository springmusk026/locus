package dev.locus.core.agent

import dev.locus.core.model.ChargedPart
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.RequestCost
import dev.locus.core.model.TokenUsage

/**
 * What one helper (sub-agent) has cost so far: its requests priced at its model's models.dev rates
 * ([ModelPrice.cost], so cache reads, writes and server-side summaries count as on any receipt).
 * [unpriced] requests went to a model without a known price, so [usd] is then a floor, as it is when a request cost more
 * than could be counted ([atLeast], [RequestCost.atLeast]). Shown in the
 * helper's sheet and per helper on the task receipt (docs/design/cost.md, "Cost per helper run").
 */
data class HelperSpend(val usd: Double = 0.0, val priced: Int = 0, val unpriced: Int = 0, val atLeast: Boolean = false) {
    /** This plus one request's [usage] at [price] (null: not known). */
    fun plus(usage: TokenUsage, price: ModelPrice?): HelperSpend =
        plus(RequestCost.of(usage, null) { price })

    /** This plus one request of [cost] (null: not known). */
    fun plus(cost: RequestCost?): HelperSpend =
        if (cost == null) copy(unpriced = unpriced + 1) else copy(usd = usd + cost.usd, priced = priced + 1, atLeast = atLeast || cost.atLeast)

    operator fun plus(other: HelperSpend) = HelperSpend(usd + other.usd, priced + other.priced, unpriced + other.unpriced, atLeast || other.atLeast)

    /** "≈$0.04", "<$0.01", with "+" when some requests had no price; null when none had one. */
    val label: String? get() = if (priced == 0) null else costLabel(usd, partial = unpriced > 0 || atLeast)

    companion object {
        /** "≈$0.04", "<$0.01", "≈$1.20+" and "≈$0.00+" (a floor): how receipts and helper sheets write an estimate; "$0.04" for a [charged] sum. */
        fun costLabel(usd: Double, partial: Boolean, charged: ChargedPart = ChargedPart.NONE): String {
            val underCent = usd > 0 && usd < 0.01
            return when {
                partial && underCent -> "≈$0.00+"
                charged == ChargedPart.ALL || underCent -> RunBudget.usd(usd)
                else -> "≈" + RunBudget.usd(usd)
            }.let { if (partial && !underCent) "$it+" else it }
        }
    }
}
