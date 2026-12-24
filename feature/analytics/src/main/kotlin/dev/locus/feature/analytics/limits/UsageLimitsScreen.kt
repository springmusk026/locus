package dev.locus.feature.analytics.limits

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.usage.AgentLimitsRow
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.data.usage.ProviderLimitsRow
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusListScreen
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.onContainer
import dev.locus.feature.analytics.R

/**
 * Usage & limits (docs/design/usage-limits.md): spend, balances and plan limits in one place. [providerName] is how a
 * saved provider's name shows (the app's `providerName`, as Insights takes it). Opened from a chat, its provider
 * ([firstProvider]) or coding agent ([firstAgent], on the computer [agentHost] unless it's null) comes first, under "This chat".
 */
@Composable
fun UsageLimitsRoute(
    onBack: () -> Unit,
    onOpenInsights: () -> Unit,
    providerName: (android.content.res.Resources, String) -> String = { _, name -> name },
    firstProvider: String? = null,
    firstAgent: String? = null,
    agentHost: String? = null,
    viewModel: UsageLimitsViewModel = hiltViewModel<UsageLimitsViewModel, UsageLimitsViewModel.Factory> { it.create(firstAgent) },
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val resources = LocalContext.current.resources
    UsageLimitsScreen(state, onBack, viewModel::refresh, onOpenInsights, providerName = { providerName(resources, it) }, firstProvider, firstAgent, agentHost)
}

@Composable
internal fun UsageLimitsScreen(
    state: UsageLimitsUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenInsights: () -> Unit,
    providerName: (String) -> String = { it },
    firstProvider: String? = null,
    firstAgent: String? = null,
    agentHost: String? = null,
) {
    LocusListScreen(
        stringResource(R.string.limits_title),
        onBack = onBack,
        subtitle = stringResource(R.string.limits_subtitle),
        actions = { RefreshAction(state.refreshing, enabled = state.report != null, onRefresh) },
    ) {
        val report = state.report
        when {
            report == null -> item(key = "loading") { LoadingState(Modifier.fillParentMaxHeight(LOADING_HEIGHT)) }
            report.providers.isEmpty() && report.agents.isEmpty() -> item(key = "empty") {
                EmptyState(stringResource(R.string.limits_empty_title), stringResource(R.string.limits_empty_body), Modifier.fillParentMaxHeight(LOADING_HEIGHT), icon = LocusIcons.Gauge)
            }
            else -> content(state, providerName, firstProvider, firstAgent, agentHost)
        }
        item(key = "insights") {
            TextButton(onClick = onOpenInsights, modifier = Modifier.padding(top = Spacing.lg)) { Text(stringResource(R.string.limits_open_insights)) }
        }
    }
}

private const val LOADING_HEIGHT = 0.7f

private fun LazyListScope.content(state: UsageLimitsUiState, providerName: (String) -> String, firstProvider: String?, firstAgent: String?, agentHost: String?) {
    val report = state.report ?: return
    // The chat's own; none when the page has nothing for it (a model on this phone).
    val (chatProviders, providers) = report.providers.partition { it.providerId == firstProvider }
    val (chatAgents, agents) = report.agents.partition { it.agentId == firstAgent }
    state.headline?.let { h -> item(key = "headline") { HeadlineCard(h, state.now, providerName) } }
    if (chatProviders.isNotEmpty() || chatAgents.isNotEmpty()) {
        item(key = "chat-label") { SectionLabel(stringResource(R.string.limits_section_chat)) }
        providerCards(chatProviders, report.pricesOn, state.now, providerName)
        agentCards(chatAgents, state.now, agentHost)
    }
    if (providers.isNotEmpty()) {
        item(key = "providers-label") { SectionLabel(stringResource(R.string.limits_section_providers)) }
        item(key = "providers-note") { SectionNote(stringResource(R.string.limits_providers_note)) }
        providerCards(providers, report.pricesOn, state.now, providerName)
    }
    if (agents.isNotEmpty()) {
        item(key = "agents-label") { SectionLabel(stringResource(R.string.limits_section_agents)) }
        item(key = "agents-note") { SectionNote(stringResource(R.string.limits_agents_note)) }
        agentCards(agents, state.now)
    }
}

private fun LazyListScope.providerCards(rows: List<ProviderLimitsRow>, pricesOn: Boolean, now: Long, providerName: (String) -> String) =
    items(rows, key = { "p-" + it.providerId }) { row -> ProviderLimitsCard(row, pricesOn, now, providerName(row.name), Modifier.padding(bottom = Spacing.md)) }

private fun LazyListScope.agentCards(rows: List<AgentLimitsRow>, now: Long, host: String? = null) =
    items(rows, key = { "a-" + it.agentId }) { row -> AgentLimitsCard(row, now, Modifier.padding(bottom = Spacing.md), host) }

/** Refresh in the top bar, a spinner while anything is being read. */
@Composable
private fun RefreshAction(refreshing: Boolean, enabled: Boolean, onRefresh: () -> Unit) {
    if (refreshing) {
        InlineSpinner(Modifier.padding(end = Spacing.lg), size = IconSize.small, contentDescription = stringResource(R.string.limits_refreshing))
    } else {
        TextButton(onClick = onRefresh, enabled = enabled) { Text(stringResource(R.string.limits_refresh)) }
    }
}

/** The limit closest to stopping work, on top. */
@Composable
private fun HeadlineCard(h: LimitHeadline, now: Long, providerName: (String) -> String) {
    val context = LocalContext.current
    val tone = LimitWords.headlineTone(h)
    val named = LimitWords.named(h, providerName)
    LocusCard(Modifier.padding(top = Spacing.sm).semantics(mergeDescendants = true) {}) {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            SupportingText(stringResource(R.string.limits_headline_label), style = LocusType.label)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    LimitWords.headline(context, named, now),
                    style = LocusType.rowTitle,
                    color = if (tone == Tone.Neutral) MaterialTheme.colorScheme.onSurface else tone.onContainer(),
                )
            }
        }
    }
}
