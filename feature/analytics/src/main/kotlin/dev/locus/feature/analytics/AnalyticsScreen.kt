package dev.locus.feature.analytics

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.repository.AnalyticsPeriod
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.designsystem.ChoiceRow
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.JoinedPiece
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusListScreen
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.UsageSource

/**
 * Insights. [providerName] is how it shows a saved provider's name: feature/analytics doesn't use core/ui, so the
 * app hands over its `providerName` (a preset's English name, "Custom" or "On this phone …", in the app's
 * language; any other name as it is). Without one, the name shows as saved.
 */
@Composable
fun AnalyticsRoute(
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
    viewModel: AnalyticsViewModel = hiltViewModel(),
    providerName: (Resources, String) -> String = { _, name -> name },
    /** Usage & limits (docs/design/usage-limits.md); null hides its row. */
    onOpenLimits: (() -> Unit)? = null,
    /** What failed in the last so many days (null: all time), in Activity; null hides its row. */
    onOpenFailures: ((days: Int?) -> Unit)? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    AnalyticsScreen(
        state,
        onBack = onBack,
        onPeriod = viewModel::setPeriod,
        onOpenConversation = onOpenConversation,
        onTurnOnPrices = viewModel::turnOnPrices,
        providerName = { providerName(resources, it) },
        onOpenLimits = onOpenLimits,
        onOpenFailures = onOpenFailures,
    )
}

@Composable
internal fun AnalyticsScreen(
    state: AnalyticsUiState,
    onBack: () -> Unit,
    onPeriod: (AnalyticsPeriod) -> Unit,
    onOpenConversation: (String) -> Unit,
    onTurnOnPrices: () -> Unit = {},
    providerName: (String) -> String = { it },
    onOpenLimits: (() -> Unit)? = null,
    onOpenFailures: ((days: Int?) -> Unit)? = null,
) {
    val report = state.report
    LocusListScreen(
        stringResource(R.string.analytics_screen_title),
        onBack = onBack,
        subtitle = stringResource(R.string.analytics_screen_subtitle),
        largeTitle = true,
    ) {
        item(key = "period") {
            ChoiceRow(
                stringResource(R.string.analytics_period_label),
                listOf(stringResource(R.string.analytics_period_week), stringResource(R.string.analytics_period_month), stringResource(R.string.analytics_period_all)),
                selected = state.period.ordinal,
                onSelect = { onPeriod(AnalyticsPeriod.entries[it]) },
            )
        }
        // Another period's report stays on screen until this one is built: say so, rather than show its numbers as this period's.
        if (report != null && report.period != state.period) {
            item(key = "updating") {
                Meter(null, Modifier.padding(top = Spacing.md), contentDescription = stringResource(R.string.analytics_updating))
            }
        }
        when {
            report == null -> item(key = "loading") { LoadingState(Modifier.fillParentMaxHeight(StateHeight)) }
            report.isEmpty -> {
                // Someone who only uses coding agents finds their figures first, not under an empty page.
                agentSpendSection(state)
                item(key = "empty") {
                    EmptyState(
                        title = stringResource(R.string.analytics_empty_title),
                        body = stringResource(R.string.analytics_empty_body),
                        icon = LocusIcons.Activity,
                        modifier = Modifier.fillParentMaxHeight(StateHeight),
                    )
                }
                item(key = "limits") { LimitsLink(onOpenLimits) }
            }
            else -> {
                figures(state, report, onTurnOnPrices, onOpenLimits)
                breakdowns(state, report, providerName, onOpenConversation, onOpenFailures?.let { open -> { open(report.period.days) } })
                agentSpendSection(state)
            }
        }
        // Your picks from Compare models: every comparison so far, whatever the period (docs/design/compare-models.md).
        if (state.picks.isNotEmpty()) {
            item(key = "picks-label") { SectionLabel(stringResource(R.string.analytics_section_picks), large = true) }
            item(key = "picks-note") { SectionNote(stringResource(R.string.analytics_picks_note), Modifier.padding(bottom = Spacing.md)) }
            item(key = "picks") { PicksList(state.picks) }
        }
    }
}

/** What the period came to: one number on the accent's colour, then the figures and the offer to turn prices on. */
private fun LazyListScope.figures(state: AnalyticsUiState, report: AnalyticsReport, onTurnOnPrices: () -> Unit, onOpenLimits: (() -> Unit)?) {
    val spend = report.hasSpend()
    item(key = "hero") {
        Column(Modifier.padding(top = Spacing.md)) { if (spend) SpendHero(report, state.catalog != null, state.prices) else TokensHero(report) }
    }
    item(key = "prices") { PricesOffer(report.cost, state.catalog != null, state.prices, onTurnOnPrices, Modifier.padding(top = Spacing.md)) }
    item(key = "figures") { FiguresList(report, Modifier.padding(top = Spacing.md)) }
    item(key = "limits") { LimitsLink(onOpenLimits, Modifier.padding(top = Spacing.md)) }
    if (spend) {
        item(key = "tokens-label") { SectionLabel(stringResource(R.string.analytics_tokens_title), large = true) }
        item(key = "tokens") { TokensList(report) }
    } else {
        item(key = "tokens") { TokenDetails(report.tokens, Modifier.padding(top = Spacing.md)) }
    }
}

/** What it went to: models, kinds of work, tools, chats and tasks, each only once there's something in it. */
private fun LazyListScope.breakdowns(
    state: AnalyticsUiState,
    report: AnalyticsReport,
    providerName: (String) -> String,
    onOpenConversation: (String) -> Unit,
    onOpenFailures: (() -> Unit)?,
) {
    // A price in a breakdown is only worth showing once something has one.
    val priced = report.cost.models.any { it.cost.priced > 0 }
    if (report.models.isNotEmpty()) {
        section("models", if (priced) R.string.analytics_section_spend_models else R.string.analytics_section_models) {
            ModelsList(report, priced) { modelTitle(it, state.catalog, state.listed, providerName) to providerName(it.providerName) }
        }
    }
    // Only worth a section once something besides chat replies used tokens.
    if (report.sources.any { it.source != UsageSource.CHAT }) {
        section("sources", if (priced) R.string.analytics_section_spend_sources else R.string.analytics_section_sources) { SourcesList(report, priced) }
    }
    if (report.tools.calls > 0) section("tools", R.string.analytics_section_tools) { ToolsList(report, onOpenFailures) }
    if (report.tools.slowest.isNotEmpty()) {
        section("slow", R.string.analytics_section_slowest) {
            SectionNote(stringResource(R.string.analytics_section_slowest_note), Modifier.padding(bottom = Spacing.md))
            SlowestTools(report.tools.slowest)
        }
    }
    if (report.chats.isNotEmpty()) section("chats", R.string.analytics_section_chats) { BusiestChats(report.chats, onOpenConversation, state.hiddenChats) }
    if (report.tasks.isNotEmpty()) section("tasks", R.string.analytics_section_tasks) { TasksList(report.tasks) }
}

private fun LazyListScope.section(key: String, @StringRes title: Int, content: @Composable () -> Unit) {
    item(key = "$key-label") { SectionLabel(stringResource(title), large = true) }
    item(key = key) { Column { content() } }
}

/** The way to Usage & limits, when there's somewhere to go: balances, rate limits and agents' plans. */
@Composable
private fun LimitsLink(onOpen: (() -> Unit)?, modifier: Modifier = Modifier) {
    if (onOpen == null) return
    JoinedPiece(0, 1, modifier) {
        ListRow(
            title = stringResource(R.string.limits_open_row),
            subtitle = stringResource(R.string.limits_open_row_hint),
            subtitleMaxLines = 2,
            leading = { ShapedIcon(LocusIcons.Gauge, tone = Tone.Brand) },
            onClick = onOpen,
            trailing = { RowChevron() },
            strong = true,
        )
    }
}

/** How much of the screen the loading and empty states take under the period switch. */
private const val StateHeight = 0.6f
