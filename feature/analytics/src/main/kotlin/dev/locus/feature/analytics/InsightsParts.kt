package dev.locus.feature.analytics

import android.content.res.Resources
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.data.repository.UsageBucket
import dev.locus.core.designsystem.BarChart
import dev.locus.core.designsystem.ChartSize
import dev.locus.core.designsystem.CodeFont
import dev.locus.core.designsystem.DateSkeleton
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.formatDateTime
import java.time.ZoneId

/** The page's one number: what it is, the number, and what it covers in words, read as one by TalkBack. */
@Composable
internal fun HeroFigure(label: String, value: String, report: AnalyticsReport, inTokens: Boolean = false) {
    val context = LocalContext.current
    // The dates the figures cover: "All" starts at the first day with anything in it, so a short history shows why 30 days and All read the same.
    val range = remember(report.from, report.to) {
        DateUtils.formatDateRange(context, report.from, report.to, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    }
    val covers = if (inTokens) pluralStringResource(R.plurals.limits_requests, report.requests, report.requests)
    else pluralStringResource(R.plurals.analytics_tokens_caption, report.requests, compactCount(report.tokens.total), report.requests)
    Column(Modifier.semantics(mergeDescendants = true) { heading() }) {
        Text(label, style = LocusType.label)
        Text(value, style = LocusType.heroFigure)
        SupportingText(stringResource(R.string.analytics_two_facts, range, covers), style = LocusType.rowSupporting)
    }
}

/** One of a few numbers side by side. */
internal data class Figure(val label: String, val value: String, val tone: Tone = Tone.Neutral)

/**
 * [figures] side by side in equal columns, or one under the other as soon as a value or a word of a label doesn't fit
 * its column: a cut "+" would turn "at least" into the total.
 */
@Composable
internal fun FigureRow(vararg figures: Figure, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val value = LocusType.figure
    val label = LocusType.chip
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val gap = with(LocalDensity.current) { Spacing.sm.roundToPx() }
        val column = (constraints.maxWidth - gap * (figures.size - 1)) / figures.size
        val fits = figures.all { f -> measurer.measure(f.value, value).size.width <= column && f.label.split(' ').all { measurer.measure(it, label).size.width <= column } }
        if (fits) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) { figures.forEach { FigureColumn(it, Modifier.weight(1f)) } }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) { figures.forEach { FigureColumn(it) } }
        }
    }
}

/** A label over its value, one item for TalkBack: "Requests, 1.2k". */
@Composable
private fun FigureColumn(figure: Figure, modifier: Modifier = Modifier) = Column(modifier.semantics(mergeDescendants = true) {}) {
    SupportingText(figure.label, style = LocusType.chip)
    if (figure.tone == Tone.Critical) Text(figure.value, style = LocusType.figure, color = Locus.colors.onCriticalContainer) else Text(figure.value, style = LocusType.figure)
}

/** A chart's keys, wrapping at a large font instead of breaking a word a letter a line. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Legends(content: @Composable FlowRowScope.() -> Unit) = FlowRow(
    horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    content = content,
)

/** A bar per day or week of [report], and under it the dates and the busiest one, or the tapped bar's date and what [describe] says of it. */
@Composable
internal fun ReportChart(
    report: AnalyticsReport,
    values: List<List<Float>>,
    colors: List<Color>,
    description: String,
    modifier: Modifier = Modifier,
    describe: @Composable (UsageBucket) -> String,
) {
    var selected by remember(report.period, report.buckets.size) { mutableStateOf<Int?>(null) }
    Column(modifier) {
        BarChart(values, colors, selected, { selected = it }, description, size = ChartSize.Compact)
        ChartCaption(report, selected, values.indices.maxByOrNull { values[it].sum() }, describe)
    }
}

@Composable
private fun ChartCaption(report: AnalyticsReport, selected: Int?, busiest: Int?, describe: @Composable (UsageBucket) -> String) {
    val picked = selected?.let(report.buckets::getOrNull)
    Column(Modifier.fillMaxWidth().padding(top = Spacing.sm)) {
        Row {
            SupportingText(date(report.buckets.first().start), Modifier.weight(1f), style = LocusType.mono)
            SupportingText(stringResource(R.string.analytics_chart_today), style = LocusType.mono)
        }
        // The scale in words, which a tapped bar replaces. One live region either way, so TalkBack reads the first pick too
        // (it announces changes to a node it already knows, not a new one).
        val said = picked?.let { stringResource(R.string.analytics_two_facts, bucketName(report, it), describe(it)) }
            ?: busiest?.let(report.buckets::getOrNull)?.let { stringResource(R.string.analytics_chart_busiest, bucketName(report, it), describe(it)) }
        Text(said.orEmpty(), Modifier.padding(top = Spacing.xxs).semantics { liveRegion = LiveRegionMode.Polite }, style = LocusType.rowSupporting)
    }
}

@Composable
private fun bucketName(report: AnalyticsReport, b: UsageBucket): String =
    if (report.bucketDays == DAYS_A_WEEK) stringResource(R.string.analytics_chart_week_of, date(b.start)) else date(b.start)

private const val DAYS_A_WEEK = 7

/** The shortest a share's bar gets. */
private const val MIN_SHARE = 0.02f

/** The one whole number a share is written with: 0.42 → 42. */
internal const val PERCENT = 100

/** Whether text is large enough (150% and up) that a row's trailing amount should move under its title. */
@Composable
internal fun largeFont(): Boolean = LocalDensity.current.fontScale >= LARGE_FONT

private const val LARGE_FONT = 1.5f

/** A share of the biggest row in a breakdown (spend, tokens). Never empty, so a small share still shows. */
@Composable
internal fun ShareBar(fraction: Float) {
    Meter(fraction.coerceIn(MIN_SHARE, 1f), tone = Tone.Brand, contentDescription = stringResource(R.string.analytics_share_description))
}

/** A row's figure on the right: its value at row-title size, in mono so columns of numbers line up. */
internal val RowFigure: TextStyle
    @Composable get() = LocusType.rowTitle.copy(fontFamily = CodeFont.family)

/** A bar's day under a chart, "10 Nov" ("11月10日" in Chinese), in the app's language. */
internal fun chartDate(resources: Resources, millis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    formatDateTime(millis, DateSkeleton.DAY_MONTH, resources.configuration.locales[0], zone)

// Read from the composition's resources, so a language change while the app runs is picked up.
@Composable
private fun date(millis: Long): String = chartDate(LocalResources.current, millis)
