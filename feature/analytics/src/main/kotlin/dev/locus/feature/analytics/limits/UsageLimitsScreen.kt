package dev.locus.feature.analytics.limits

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.usage.AgentLimitsRow
import dev.locus.core.data.usage.LimitHeadline
import dev.locus.core.data.usage.ProviderLimitsRow
import dev.locus.core.data.usage.UsageLimitsReport
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusListScreen
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.StateSurface
import dev.locus.core.designsystem.Tone
import dev.locus.core.llm.ChatGptErrors
import dev.locus.core.model.SettingsDestination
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
    onOpenAgents: () -> Unit,
    providerName: (android.content.res.Resources, String) -> String = { _, name -> name },
    firstProvider: String? = null,
    firstAgent: String? = null,
    agentHost: String? = null,
    viewModel: UsageLimitsViewModel = hiltViewModel<UsageLimitsViewModel, UsageLimitsViewModel.Factory> { it.create(firstAgent) },
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val resources = LocalContext.current.resources
    UsageLimitsScreen(state, onBack, viewModel::refresh, onOpenInsights, onOpenAgents, providerName = { providerName(resources, it) }, firstProvider, firstAgent, agentHost)
}

@Composable
internal fun UsageLimitsScreen(
    state: UsageLimitsUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenInsights: () -> Unit,
    onOpenAgents: () -> Unit = {},
    providerName: (String) -> String = { it },
    firstProvider: String? = null,
    firstAgent: String? = null,
    agentHost: String? = null,
) {
    LocusListScreen(
        stringResource(R.string.limits_title),
        onBack = onBack,
        largeTitle = true,
        actions = { RefreshAction(state.refreshing, enabled = state.report != null, onRefresh) },
    ) {
        val report = state.report
        when {
            report == null -> item(key = "loading") { LoadingState(Modifier.fillParentMaxHeight(LOADING_HEIGHT)) }
            report.isEmpty -> item(key = "empty") {
                EmptyState(stringResource(R.string.limits_empty_title), stringResource(R.string.limits_empty_body), Modifier.fillParentMaxHeight(LOADING_HEIGHT), icon = LocusIcons.Gauge) { SettingsLink(SettingsDestination.Models) }
            }
            else -> content(state, providerName, firstProvider, firstAgent, agentHost, onOpenAgents)
        }
        item(key = "insights") {
            MainButton(stringResource(R.string.limits_open_insights), onOpenInsights, Modifier.fillMaxWidth().padding(top = Spacing.md), tonal = true)
        }
        if (report != null && !report.isEmpty) item(key = "note") { SectionNote(stringResource(R.string.limits_note), Modifier.padding(top = Spacing.lg)) }
    }
}

private const val LOADING_HEIGHT = 0.7f

private val UsageLimitsReport.isEmpty: Boolean get() = providers.isEmpty() && agents.isEmpty()

private fun LazyListScope.content(state: UsageLimitsUiState, providerName: (String) -> String, firstProvider: String?, firstAgent: String?, agentHost: String?, onOpenAgents: () -> Unit) {
    val report = state.report ?: return
    // The chat's own; none when the page has nothing for it (a model on this phone).
    val (chatProviders, providers) = report.providers.partition { it.providerId == firstProvider }
    val (chatAgents, agents) = report.agents.partition { it.agentId == firstAgent }
    val top = state.headline
    // The plan whose limit the top card is about: its link is the card's button, so it isn't on the plan's own card too.
    val plan = report.providers.firstOrNull { it.plan && it.hit != null && top is LimitHeadline.Reached && it.name == top.name }
    if (top != null) item(key = "headline") { HeadlineCard(top, state.now, providerName, plan = plan != null, onOpenAgents) }
    val providerCard: @Composable (ProviderLimitsRow) -> Unit = {
        ProviderLimitsCard(it, report.pricesOn, state.now, providerName(it.name), Modifier.padding(bottom = Spacing.md), linked = it === plan)
    }
    if (chatProviders.isNotEmpty() || chatAgents.isNotEmpty()) {
        item(key = "chat-label") { SectionLabel(stringResource(R.string.limits_section_chat), large = true) }
        providerCards(chatProviders, providerCard)
        agentCards(chatAgents, state.now, agentHost)
    }
    if (providers.isNotEmpty()) {
        item(key = "providers-label") { SectionLabel(stringResource(R.string.limits_section_providers), large = true) }
        providerCards(providers, providerCard)
    }
    if (agents.isNotEmpty()) {
        item(key = "agents-label") { SectionLabel(stringResource(R.string.limits_section_agents), large = true) }
        agentCards(agents, state.now)
    }
}

private fun LazyListScope.providerCards(rows: List<ProviderLimitsRow>, card: @Composable (ProviderLimitsRow) -> Unit) =
    items(rows, key = { "p-" + it.providerId }) { card(it) }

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

/**
 * The limit closest to stopping work, on top: whose it is and how it stands, filled only once it's near or reached. Then it
 * ends in what the person can do: see the ChatGPT [plan]'s usage, or go to where another model or coding agent is chosen.
 */
@Composable
private fun HeadlineCard(h: LimitHeadline, now: Long, providerName: (String) -> String, plan: Boolean, onOpenAgents: () -> Unit) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val settings = Locus.settings
    val tone = LimitWords.headlineTone(h)
    val named = LimitWords.named(h, providerName)
    StateSurface(tone) {
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            StateHeader(named.name, tone, label = HeadlineWords.label(context, h), icon = LocusIcons.Gauge)
            HeadlineWords.line(context, named, now)?.let { Text(it, Modifier.padding(top = Spacing.md), style = LocusType.rowTitle) }
        }
        val button = Modifier.fillMaxWidth().padding(top = Spacing.lg)
        when {
            tone == Tone.Neutral -> Unit
            plan -> MainButton(stringResource(R.string.limits_plan_open), { uri.openUri(ChatGptErrors.USAGE_URL) }, button, icon = LocusIcons.OpenExternal)
            h is LimitHeadline.Window -> MainButton(stringResource(R.string.limits_other_agent), onOpenAgents, button)
            else -> MainButton(stringResource(R.string.limits_other_model), { settings?.open(SettingsDestination.Models) }, button)
        }
    }
}
