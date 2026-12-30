package dev.locus.feature.analytics

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import dev.locus.core.data.repository.AnalyticsPeriod
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.data.repository.CostEstimate
import dev.locus.core.data.repository.TokenTotals
import dev.locus.core.designsystem.ChartLegend
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.disclosureTurn
import dev.locus.core.designsystem.durationLabel
import kotlin.math.roundToInt

/** Total tokens as the page's number, when nothing has a price. */
@Composable
internal fun TokensHero(report: AnalyticsReport) = StateSurface(Tone.Brand) {
    HeroFigure(stringResource(R.string.analytics_tokens_title), compactCount(report.tokens.total), report, inTokens = true)
    TokensChart(report, Modifier.padding(top = Spacing.md))
}

/** Tokens under the spend: the total, what went in and out, per day, and the accounting behind Details. */
@Composable
internal fun TokensList(report: AnalyticsReport) = JoinedList {
    piece {
        Column(Modifier.padding(Spacing.lg)) {
            Text(compactCount(report.tokens.total), style = LocusType.figure)
            TokensChart(report, Modifier.padding(top = Spacing.xs))
        }
    }
    if (report.tokens.hasDetails) piece { DetailsRow(report.tokens) }
}

/** [TokensList]'s Details on its own, under [TokensHero]. */
@Composable
internal fun TokenDetails(tokens: TokenTotals, modifier: Modifier = Modifier) {
    if (tokens.hasDetails) JoinedPiece(0, 1, modifier) { DetailsRow(tokens) }
}

private val TokenTotals.hasDetails: Boolean get() = cacheRead > 0 || cacheWrite > 0 || reasoning > 0 || estimated > 0

/** The in and out split with the share that came from the cache, and a bar per day or week. */
@Composable
private fun TokensChart(report: AnalyticsReport, modifier: Modifier = Modifier) {
    val t = report.tokens
    val out = MaterialTheme.colorScheme.primary
    val input = out.copy(alpha = Emphasis.series)
    Column(modifier) {
        Legends {
            ChartLegend(input, stringResource(R.string.analytics_tokens_input, compactCount(t.input)))
            ChartLegend(out, stringResource(R.string.analytics_tokens_output, compactCount(t.output)))
            t.cachedShare?.let { SupportingText(stringResource(R.string.analytics_tokens_cached, (it * PERCENT).roundToInt()), style = LocusType.mono) }
        }
        ReportChart(
            report,
            values = report.buckets.map { listOf(it.tokens.input.toFloat(), it.tokens.output.toFloat()) },
            colors = listOf(input, out),
            description = stringResource(if (report.bucketDays == 1) R.string.analytics_tokens_chart_day else R.string.analytics_tokens_chart_week, compactCount(t.total)),
            modifier = Modifier.padding(top = Spacing.lg),
        ) { b -> pluralStringResource(R.plurals.analytics_tokens_caption, b.requests, compactCount(b.tokens.total), b.requests) }
    }
}

/** The token accounting, for whoever checks cache hits or a bill: the cache's reads and writes, thinking, and what is Locus's estimate. */
@Composable
private fun DetailsRow(t: TokenTotals) {
    var open by rememberSaveable { mutableStateOf(false) }
    val turn by animateFloatAsState(disclosureTurn(open))
    ListRow(
        title = stringResource(R.string.analytics_details),
        onClick = { open = !open },
        trailing = {
            Icon(LocusIcons.Disclosure, contentDescription = stringResource(if (open) R.string.analytics_details_hide else R.string.analytics_details_show), modifier = Modifier.size(IconSize.medium).rotate(turn))
        },
        meta = if (!open) null else ({ Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) { tokenNotes(t).forEach { SupportingText(it, style = LocusType.rowSupporting) } } }),
        strong = true,
    )
}

@Composable
private fun tokenNotes(t: TokenTotals): List<String> = listOfNotNull(
    // Writes cost more than fresh input, reads far less.
    when {
        t.cacheWrite1h > 0 -> stringResource(R.string.analytics_tokens_cache_1h, compactCount(t.cacheRead), compactCount(t.cacheWrite), compactCount(t.cacheWrite1h))
        t.cacheRead > 0 || t.cacheWrite > 0 -> stringResource(R.string.analytics_tokens_cache, compactCount(t.cacheRead), compactCount(t.cacheWrite))
        else -> null
    },
    // Google reports no cache writes for Gemini 4: those in the line above are Locus's estimate.
    if (t.cacheWriteEstimated > 0) stringResource(R.string.analytics_tokens_cache_estimated, compactCount(t.cacheWriteEstimated)) else null,
    if (t.reasoning > 0) stringResource(R.string.analytics_tokens_thinking, compactCount(t.reasoning)) else null,
    // Requests that broke off before the provider said what they used are in the counts from Locus's estimate.
    if (t.estimated > 0) stringResource(R.string.analytics_tokens_estimated, compactCount(t.estimated)) else null,
)

/** What was spent today, in 7 and in 30 days, and how many requests there were and how long replies take. */
@Composable
internal fun FiguresList(report: AnalyticsReport, modifier: Modifier = Modifier) {
    val cost = report.cost
    val resources = LocalResources.current
    JoinedList(modifier) {
        // Only with something to say: no row of dashes while prices are off or nothing has one.
        if (cost.month.priced > 0 && (cost.pricesOn || cost.month.charged > 0)) piece {
            FigureRow(*otherSpends(report).map { (label, spend) -> Figure(stringResource(label), costLabel(resources, spend)) }.toTypedArray(), modifier = Modifier.padding(Spacing.lg))
        }
        piece {
            Column(Modifier.padding(Spacing.lg)) {
                FigureRow(
                    Figure(stringResource(R.string.analytics_speed_requests), compactCount(report.requests.toLong())),
                    Figure(stringResource(R.string.analytics_speed_median), report.replyMedianMs?.let { durationLabel(it) } ?: "–"),
                    Figure(stringResource(R.string.analytics_speed_slowest), report.replyP95Ms?.let { durationLabel(it) } ?: "–"),
                )
                report.firstTokenMedianMs?.let { median ->
                    SupportingText(
                        report.firstTokenP95Ms?.let { stringResource(R.string.analytics_speed_first_token_slowest, durationLabel(median), durationLabel(it)) }
                            ?: stringResource(R.string.analytics_speed_first_token, durationLabel(median)),
                        Modifier.padding(top = Spacing.sm),
                        style = LocusType.rowSupporting,
                    )
                }
            }
        }
    }
}

/** The spend today, in 7 and in 30 days, without the period the big number above is already about. */
internal fun otherSpends(report: AnalyticsReport): List<Pair<Int, CostEstimate>> {
    val cost = report.cost
    val shown = report.period.takeIf { report.hasSpend() }
    return listOfNotNull(
        R.string.analytics_cost_today to cost.today,
        (R.string.analytics_cost_week to cost.week).takeIf { shown != AnalyticsPeriod.Week },
        (R.string.analytics_cost_month to cost.month).takeIf { shown != AnalyticsPeriod.Month },
    )
}
