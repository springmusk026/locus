package dev.locus.feature.analytics

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.data.repository.ToolStats
import dev.locus.core.data.repository.ToolTiming
import dev.locus.core.designsystem.ChartLegend
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SplitBar
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.accentFor
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.durationLabel
import dev.locus.core.designsystem.localizedToolActivity
import dev.locus.core.model.toolLabelText
import kotlin.math.roundToInt

/** How tool calls went, per day, with [onOpenFailures] what failed, and who said yes to them. */
@Composable
internal fun ToolsList(report: AnalyticsReport, onOpenFailures: (() -> Unit)? = null) {
    val tools = report.tools
    JoinedList {
        piece {
            Column(Modifier.padding(Spacing.lg)) {
                FigureRow(
                    Figure(stringResource(R.string.analytics_tools_calls), compactCount(tools.calls.toLong())),
                    Figure(stringResource(R.string.analytics_tools_succeeded), tools.successRate?.let { stringResource(R.string.analytics_tools_success_rate, (it * PERCENT).roundToInt()) } ?: "–"),
                    Figure(stringResource(R.string.analytics_tools_failed), tools.failures.toString(), if (tools.failures > 0) Tone.Critical else Tone.Neutral),
                )
                ReportChart(
                    report,
                    values = report.buckets.map { listOf((it.toolCalls - it.toolFailures).toFloat(), it.toolFailures.toFloat()) },
                    colors = listOf(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.series), Locus.colors.critical),
                    description = pluralStringResource(if (report.bucketDays == 1) R.plurals.analytics_tools_chart_day else R.plurals.analytics_tools_chart_week, tools.failures, tools.calls, tools.failures),
                    modifier = Modifier.padding(top = Spacing.lg),
                ) { b -> callsText(b.toolCalls, b.toolFailures) }
            }
        }
        if (onOpenFailures != null && tools.failures > 0) piece {
            ListRow(title = stringResource(R.string.analytics_tools_see_failed), onClick = onOpenFailures, trailing = { RowChevron() })
        }
        piece { DecisionSplit(tools, Modifier.padding(Spacing.lg)) }
    }
}

/** "88 calls · 7 failed". */
@Composable
private fun callsText(calls: Int, failed: Int): String =
    if (failed > 0) pluralStringResource(R.plurals.analytics_tools_caption_failed, calls, calls, failed) else pluralStringResource(R.plurals.analytics_tools_caption, calls, calls)

/** Who said yes: ran on its own, you approved, or blocked (by you or a policy). */
@Composable
private fun DecisionSplit(tools: ToolStats, modifier: Modifier = Modifier) {
    val auto = MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.series)
    val approved = MaterialTheme.colorScheme.primary
    val denied = Locus.colors.caution
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        SupportingText(stringResource(R.string.analytics_tools_approvals), style = LocusType.label)
        SplitBar(listOf(tools.autoAllowed to auto, tools.userApproved to approved, tools.denied to denied))
        Legends {
            ChartLegend(auto, stringResource(R.string.analytics_tools_auto, tools.autoAllowed))
            ChartLegend(approved, stringResource(R.string.analytics_tools_approved, tools.userApproved))
            ChartLegend(denied, stringResource(R.string.analytics_tools_blocked, tools.denied))
        }
    }
}

/** The slowest tools in words. Two with the same words (a connector's) are told apart by their id. */
@Composable
internal fun SlowestTools(slowest: List<ToolTiming>) {
    val resources = LocalResources.current
    val titles = slowest.map { slowToolTitle(resources, it.name) }
    JoinedList {
        slowest.forEachIndexed { i, t ->
            piece {
                val calls = callsText(t.calls, t.failures)
                ListRow(
                    title = titles[i],
                    titleMaxLines = 2,
                    subtitle = if (titles.count { it == titles[i] } > 1) "${t.name} · $calls" else calls,
                    subtitleMaxLines = 2,
                    leading = { ShapedIcon(accentFor(t.name).second, size = IconSize.tile) },
                    trailing = {
                        Column(horizontalAlignment = Alignment.End) {
                            Text(durationLabel(t.p95Ms), style = RowFigure)
                            SupportingText(stringResource(R.string.analytics_slow_average, durationLabel(t.avgMs)), style = LocusType.mono)
                        }
                    },
                    strong = true,
                )
            }
        }
    }
}

/**
 * What the tool does, in a few words ("Ask a helper", "Wait for helpers"); its kind of work when the
 * wording needs arguments. In the user's language; the choice is made on core/model's English label.
 */
internal fun slowToolTitle(resources: android.content.res.Resources, name: String): String {
    val label = toolLabelText(name, "{}", done = false)
    return if (label.english.let { '…' in it || it == name }) localizedToolActivity(resources, name) else label.asString(resources)
}
