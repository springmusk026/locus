package dev.locus.feature.analytics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.locus.core.data.repository.AnalyticsReport
import dev.locus.core.data.repository.ChatUsage
import dev.locus.core.data.repository.CostEstimate
import dev.locus.core.data.repository.ModelList
import dev.locus.core.data.repository.ModelUsage
import dev.locus.core.data.repository.TaskRuns
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ModelLogo
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.relativeTimeInSentence
import dev.locus.core.designsystem.shownChatTitle
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.model.ModelNames
import dev.locus.core.model.ModelPickTally
import dev.locus.core.model.UsageSource

/** One line of a breakdown: what it went to, its spend when it has one, its tokens and requests, and its share of the biggest. */
private data class Part(val title: String, val tokens: Long, val requests: Int, val cost: CostEstimate?, val via: String? = null, val logo: (@Composable () -> Unit)? = null)

/** [parts] by spend when some have a price ([priced]), else by tokens. */
@Composable
private fun PartsList(parts: List<Part>, priced: Boolean) {
    val most = parts.maxOfOrNull { it.weight(priced) }?.takeIf { it > 0 } ?: 1.0
    JoinedList { parts.sortedByDescending { it.weight(priced) }.forEach { p -> piece { PartRow(p, priced, (p.weight(priced) / most).toFloat()) } } }
}

private fun Part.weight(priced: Boolean): Double = if (priced) cost?.usd ?: 0.0 else tokens.toDouble()

@Composable
private fun PartRow(p: Part, priced: Boolean, share: Float) {
    val cost = p.cost?.takeIf { priced }
    val tokens = stringResource(R.string.analytics_row_tokens, compactCount(p.tokens))
    val spend = cost?.let { costLabel(LocalResources.current, it) }
    val requests = pluralStringResource(R.plurals.limits_requests, p.requests, p.requests)
    val unpriced = cost?.takeIf { it.unpriced > 0 && it.priced > 0 }?.let { pluralStringResource(R.plurals.analytics_cost_row_unpriced, it.unpriced, it.unpriced, it.requests) }
    val stacked = largeFont()
    val figures = if (stacked) listOfNotNull(spend, tokens) else emptyList()
    Column {
        ListRow(
            title = p.title,
            titleMaxLines = 2,
            subtitle = (figures + listOfNotNull(p.via?.let { stringResource(R.string.analytics_models_via, it) }, unpriced ?: requests)).joinToString(" · "),
            subtitleMaxLines = Int.MAX_VALUE,
            leading = p.logo,
            trailing = if (stacked) null else ({ PartFigure(spend ?: compactCount(p.tokens).takeIf { !priced }, tokens.takeIf { priced }) }),
            strong = true,
        )
        // The row's whole width, whatever its figure's: the bars are for comparing.
        if (!priced || (cost?.priced ?: 0) > 0) Box(Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md)) { ShareBar(share) }
    }
}

/** The spend over its tokens; the tokens alone, in words where the others have a spend. */
@Composable
private fun PartFigure(figure: String?, under: String?) = Column(horizontalAlignment = Alignment.End) {
    if (figure != null) Text(figure, style = RowFigure, maxLines = 1, softWrap = false)
    if (under != null) SupportingText(under, style = LocusType.mono)
}

/** Each model, named as [names] says (its title and its provider's), with what it cost and used. */
@Composable
internal fun ModelsList(report: AnalyticsReport, priced: Boolean, names: (ModelUsage) -> Pair<String, String>) = PartsList(
    report.models.map { m ->
        val (title, provider) = names(m)
        Part(
            title, m.tokens, m.requests, report.cost.models.firstOrNull { it.providerId == m.providerId && it.model == m.model }?.cost,
            via = provider.takeIf { m.model.isNotBlank() },
            logo = { if (m.model.isNotBlank()) ModelLogo(m.model, size = IconSize.tile) else ProviderBadge(m.providerName, m.providerUrl, m.onDevice, size = IconSize.tile) },
        )
    },
    priced,
)

/** Chat replies, helpers and side jobs (titles, summaries, the reviewer…). */
@Composable
internal fun SourcesList(report: AnalyticsReport, priced: Boolean) =
    PartsList(report.sources.map { s -> Part(sourceLabel(s.source), s.tokens, s.requests, report.cost.sources.firstOrNull { it.source == s.source }?.cost) }, priced)

@Composable
internal fun sourceLabel(source: UsageSource): String = stringResource(
    when (source) {
        UsageSource.CHAT -> R.string.analytics_source_chat
        UsageSource.HELPER -> R.string.analytics_source_helper
        UsageSource.TITLE -> R.string.analytics_source_title
        UsageSource.SUGGESTIONS -> R.string.analytics_source_suggestions
        UsageSource.COMPACTION -> R.string.analytics_source_compaction
        UsageSource.REVIEWER -> R.string.analytics_source_reviewer
        UsageSource.REFLECTION -> R.string.analytics_source_reflection
        UsageSource.SIDE_QUESTION -> R.string.analytics_source_side_question
        UsageSource.MEMORY_TIDY -> R.string.analytics_source_memory_tidy
        UsageSource.MEMORY_SUGGEST -> R.string.analytics_source_memory_suggest
        UsageSource.TEXT_ACTION -> R.string.analytics_source_text_action
        UsageSource.OTHER -> R.string.analytics_source_other
    },
)

@Composable
internal fun BusiestChats(chats: List<ChatUsage>, onOpen: (String) -> Unit, hidden: Set<String>) = JoinedList {
    chats.forEach { c ->
        piece {
            ListRow(
                title = if (c.conversationId in hidden) stringResource(R.string.analytics_locked_chat) else shownChatTitle(c.title),
                titleMaxLines = 2,
                subtitle = pluralStringResource(R.plurals.analytics_chats_summary, c.toolCalls, compactCount(c.tokens), c.requests, c.toolCalls),
                subtitleMaxLines = 2,
                onClick = { onOpen(c.conversationId) },
                trailing = { RowChevron() },
                strong = true,
            )
        }
    }
}

@Composable
internal fun TasksList(tasks: List<TaskRuns>) = JoinedList {
    tasks.forEach { t ->
        piece {
            ListRow(
                title = t.title,
                titleMaxLines = 2,
                subtitle = listOfNotNull(
                    pluralStringResource(R.plurals.analytics_tasks_runs, t.runs, t.runs),
                    t.lastRunAt?.let { stringResource(R.string.analytics_tasks_last_run, relativeTimeInSentence(it)) },
                ).joinToString(" · "),
                subtitleMaxLines = 2,
                trailing = {
                    when (t.enabled) {
                        false -> LocusChip(stringResource(R.string.analytics_tasks_paused))
                        null -> LocusChip(stringResource(R.string.analytics_tasks_removed))
                        true -> Unit
                    }
                },
                strong = true,
            )
        }
    }
}

/**
 * Your picks (docs/design/compare-models.md): one row per pair of models compared, each side with how often its
 * answer was kept ("3 – 1"). TalkBack reads a row as one sentence.
 */
@Composable
internal fun PicksList(picks: List<ModelPickTally>) = JoinedList {
    picks.forEach { p ->
        piece {
            val first = ModelNames.display(p.first.model)
            val second = ModelNames.display(p.second.model)
            val said = stringResource(R.string.analytics_picks_row_description, first, p.firstKept, second, p.secondKept)
            // One line per model of the pair, its count at the end, so long names never squeeze the figures.
            Column(
                Modifier.fillMaxWidth().padding(Spacing.lg).semantics(mergeDescendants = true) { contentDescription = said },
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                listOf(first to p.firstKept, second to p.secondKept).forEach { (name, kept) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f), style = LocusType.rowTitle, maxLines = 2)
                        Text(stringResource(R.string.analytics_picks_count, kept), Modifier.padding(start = Spacing.md), style = RowFigure)
                    }
                }
            }
        }
    }
}

/**
 * The name the model picker shows: the provider's own name for the model, else the models.dev
 * catalogue's, else its id as every screen names it ([dev.locus.core.model.ModelNames.display]).
 */
internal fun modelTitle(
    m: ModelUsage,
    catalog: ModelCatalogIndex?,
    listed: Map<String, ModelList>,
    providerName: (String) -> String = { it },
): String {
    if (m.model.isBlank()) return providerName(m.providerName)
    val fromProvider = m.providerId?.let { (listed[it] as? ModelList.Loaded)?.models?.firstOrNull { r -> r.id == m.model }?.displayName }
    val known = fromProvider?.takeIf { it.isNotBlank() && it != m.model }
        ?: m.format?.let { catalog?.lookup(m.providerUrl, it, m.model)?.name?.takeIf(String::isNotBlank) }
    return dev.locus.core.model.ModelNames.display(m.model, known)
}
