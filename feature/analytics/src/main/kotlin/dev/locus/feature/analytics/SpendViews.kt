package dev.locus.feature.analytics

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.data.repository.CostEstimate
import dev.locus.core.data.repository.CostReport
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.usdEstimate
import dev.locus.core.designsystem.usdText

/** Whether the period's spend can be said at all: some of it has a price or was charged. */
internal fun AnalyticsReport.hasSpend(): Boolean = (cost.pricesOn || cost.period.charged > 0) && cost.period.priced > 0

/**
 * The period's spend, from what OpenRouter says it charged and the opt-in models.dev prices for the rest, per bar of
 * the period, and what the number rests on. "≈" marks an estimate, "+" that some requests had no price.
 */
@Composable
internal fun SpendHero(report: AnalyticsReport, catalogLoaded: Boolean, prices: PricesSetup) {
    val cost = report.cost
    val resources = LocalResources.current
    StateSurface(Tone.Brand) {
        HeroFigure(
            stringResource(if (cost.allCharged) R.string.analytics_cost_title else R.string.analytics_section_spend),
            costLabel(resources, cost.period),
            report,
        )
        if (cost.buckets.size == report.buckets.size && cost.buckets.any { it.priced > 0 }) {
            ReportChart(
                report,
                values = cost.buckets.map { listOf(it.usd.toFloat()) },
                colors = listOf(MaterialTheme.colorScheme.primary),
                description = resources.getString(chartTitle(cost.period.allCharged, report.bucketDays == 1), costLabel(resources, cost.period)),
                modifier = Modifier.padding(top = Spacing.lg),
            ) { b -> costLabel(resources, cost.buckets[report.buckets.indexOf(b)]) }
        }
        val note = costNote(resources, cost, catalogLoaded, prices).takeIf { costAction(cost, catalogLoaded, prices) == null && prices == PricesSetup.Idle }
        (listOfNotNull(note) + costSources(cost).map { stringResource(it) }).forEach { SupportingText(it, Modifier.padding(top = Spacing.sm)) }
    }
}

/**
 * What to do about prices: the offer to turn them on (they're opt-in), fetching them, or that they couldn't be loaded;
 * or in words why there's no spend. Nothing when the spend speaks for itself.
 */
@Composable
internal fun PricesOffer(cost: CostReport, catalogLoaded: Boolean, prices: PricesSetup, onTurnOnPrices: () -> Unit, modifier: Modifier = Modifier) {
    val note = costNote(LocalResources.current, cost, catalogLoaded, prices) ?: return
    val spoken = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    val action = costAction(cost, catalogLoaded, prices)
    when {
        prices == PricesSetup.Fetching -> Row(modifier.then(spoken), Arrangement.spacedBy(Spacing.sm), Alignment.CenterVertically) {
            InlineSpinner(size = IconSize.small)
            SupportingText(note, style = LocusType.rowSupporting)
        }
        action == CostAction.TryAgain && prices == PricesSetup.Failed -> StateSurface(Tone.Critical, modifier) {
            StateHeader(stringResource(R.string.analytics_prices_failed_title), Tone.Critical, spoken, icon = LocusIcons.Alert)
            Text(note, Modifier.padding(top = Spacing.md), style = LocusType.rowSupporting)
            MainButton(stringResource(R.string.analytics_cost_try_again), onTurnOnPrices, Modifier.fillMaxWidth().padding(top = Spacing.lg))
        }
        action != null -> JoinedPiece(0, 1, modifier, color = MaterialTheme.colorScheme.secondaryContainer) {
            Column(Modifier.padding(Spacing.lg)) {
                Text(stringResource(R.string.analytics_section_spend), style = LocusType.rowTitleStrong)
                SupportingText(note, spoken.padding(top = Spacing.xxs), style = LocusType.rowSupporting)
                val label = if (action == CostAction.TurnOn) R.string.analytics_cost_turn_on else R.string.analytics_cost_try_again
                MainButton(stringResource(label), onTurnOnPrices, Modifier.fillMaxWidth().padding(top = Spacing.lg))
            }
        }
        // The hero says it when there's a spend to say it about.
        cost.period.priced == 0 -> SectionNote(note, modifier.then(spoken))
    }
}

/**
 * A spend in words: "≈$1.24", "$1.24" when all of it is what was charged, "≈$1.24+" when some requests had no price, "<$0.01",
 * "Unknown" when none had one (never $0), and "–" when nothing ran.
 */
internal fun costLabel(resources: Resources, c: CostEstimate): String = when {
    c.requests == 0 -> "–"
    c.unknown -> resources.getString(R.string.analytics_cost_unknown)
    else -> {
        // Money the language's way ("≈1,24 US$" in Spanish); the stored estimate stays in dollars.
        if (c.usd <= 0.0 || c.allCharged) {
            usdText(resources, c.usd).let { if (c.partial) resources.getString(dev.locus.core.designsystem.R.string.designsystem_money_or_more, it) else it }
        } else {
            usdEstimate(resources, c.usd, c.partial)
        }
    }
}

/**
 * Why the spend reads as it does, when it isn't simply priced: prices off, being fetched, not loaded,
 * or some requests unpriced. [catalogLoaded]: the models.dev list is in memory; [setup]: the card's
 * "Turn on prices" action.
 */
internal fun costNote(resources: Resources, cost: CostReport, catalogLoaded: Boolean = true, setup: PricesSetup = PricesSetup.Idle): String? = when {
    setup == PricesSetup.Fetching -> resources.getString(R.string.analytics_cost_note_fetching)
    cost.allCharged && setup != PricesSetup.Failed -> resources.getString(R.string.analytics_cost_note_charged)
    !cost.pricesOn -> resources.getString(R.string.analytics_cost_note_off)
    setup == PricesSetup.Failed -> resources.getString(R.string.analytics_cost_note_failed)
    !catalogLoaded && cost.needsList -> resources.getString(cost.notLoaded)
    cost.month.unknown -> resources.getString(R.string.analytics_cost_note_no_price)
    cost.month.unpriced > 0 ->
        resources.getQuantityString(R.plurals.analytics_cost_note_unpriced, cost.month.requests, cost.month.unpriced, cost.month.requests)
    cost.month.requests > 0 -> resources.getString(R.string.analytics_cost_note_priced)
    else -> null
}

/** The spend card's action under its note. */
internal enum class CostAction { TurnOn, TryAgain }

/** What part of the spend rests on, besides listed prices: estimated cache writes (Google doesn't report Gemini 4's), charges, other rates. */
private fun costSources(cost: CostReport): List<Int> = listOfNotNull(
    R.string.analytics_cost_note_gemini_writes.takeIf { cost.pricesOn && cost.writesEstimated },
    R.string.analytics_cost_note_part_charged.takeIf { !cost.allCharged && cost.month.charged + cost.period.charged > 0 },
    // Requests without any price are counted in the note before these.
    R.string.analytics_cost_note_at_least.takeIf { cost.month.atLeast + cost.period.atLeast > 0 }
        ?: R.string.analytics_cost_note_rough.takeIf { cost.month.rough + cost.period.rough > 0 },
)

/** The spend chart's description, by whether all of it was [charged] and its bars are [daily]. */
private fun chartTitle(charged: Boolean, daily: Boolean): Int = when {
    charged -> if (daily) R.string.analytics_cost_chart_day_charged else R.string.analytics_cost_chart_week_charged
    daily -> R.string.analytics_cost_chart_day
    else -> R.string.analytics_cost_chart_week
}

/** "Turn on prices" while they're off; "Try again" when they're on but couldn't be loaded; else none. */
internal fun costAction(cost: CostReport, catalogLoaded: Boolean, setup: PricesSetup): CostAction? = when {
    setup == PricesSetup.Fetching -> null
    setup == PricesSetup.Failed && cost.pricesOn -> CostAction.TryAgain
    // A spend that was all charged needs no price list.
    cost.allCharged -> null
    !cost.pricesOn -> CostAction.TurnOn
    !catalogLoaded && cost.needsList -> CostAction.TryAgain
    else -> null
}

/**
 * Whether the missing price list is why a request has no price. Not when every request has one without it: charged ones and
 * a model on the phone's (free) do.
 */
private val CostReport.needsList: Boolean get() = month.unpriced + period.unpriced > 0 || month.requests + period.requests == 0

/** What the missing list means: beside a figure for the requests that need no list, the spend isn't unknown, only short. */
private val CostReport.notLoaded: Int
    get() = if (month.priced + period.priced > 0) R.string.analytics_cost_note_part_loaded else R.string.analytics_cost_note_not_loaded
