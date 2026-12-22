package dev.locus.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.locus.core.agent.ContextBreakdown
import dev.locus.core.agent.ContextBreakdown.Section
import dev.locus.core.designsystem.Accent
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.IconTile
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SettingsLink
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SplitBar
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.meterPercent
import dev.locus.core.model.SettingsDestination
import kotlin.math.roundToInt

/** What the context sheet knows about the chat's latest request (`/context`). */
internal sealed interface BreakdownState {
    /** Being worked out, off the main thread. */
    data object Loading : BreakdownState

    /** Nothing has been sent in this chat yet. */
    data object NothingSent : BreakdownState

    /** Sent, but the request isn't kept any more (kept in memory only: the app restarted, or other chats pushed it out). */
    data object NotKept : BreakdownState

    data class Ready(val breakdown: ContextBreakdown) : BreakdownState
}

/** The context sheet's actions: Summarise now (null when it can't run now), "What was sent", and closing. */
@Immutable
internal class ContextSheetActions(val onCompact: (() -> Unit)? = null, val onShowSent: () -> Unit = {}, val onDismiss: () -> Unit = {})

/**
 * The context sheet, from the header's meter or `/context`: how full the window is, what the last request held part by
 * part ([ContextBreakdown], from the exact request sent), this chat's totals and cache use, and "What was sent". The
 * subtitle names the chat's model from [controls] as the composer's pill does.
 */
@Composable
internal fun ContextSheet(
    tokens: ChatTokens,
    provider: ChatProvider?,
    breakdown: BreakdownState,
    actions: ContextSheetActions,
    controls: ChatControls = ChatControls(),
) {
    LocusSheet(
        title = stringResource(R.string.chat_tokens_title),
        subtitle = provider?.let { contextSheetSubtitle(it, controls) },
        onDismiss = actions.onDismiss,
        action = stringResource(R.string.chat_tokens_summarise_now).takeIf { actions.onCompact != null },
        onAction = actions.onCompact,
    ) {
        if (breakdown == BreakdownState.NothingSent) {
            SupportingText(stringResource(R.string.chat_context_nothing_sent), style = LocusType.rowSupporting)
        } else {
            val ready = (breakdown as? BreakdownState.Ready)?.breakdown
            if (tokens.context > 0 || ready != null) {
                ContextTotal(tokens, ready, actions.onDismiss)
                GroupDivider(inset = 0.dp)
            }
            // Polite live region, so a screen reader announces the result replacing "Loading".
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                when (breakdown) {
                    BreakdownState.Loading -> SupportingText(stringResource(R.string.chat_context_loading), style = LocusType.rowSupporting)
                    BreakdownState.NotKept -> SupportingText(stringResource(R.string.chat_context_not_kept), style = LocusType.rowSupporting)
                    is BreakdownState.Ready -> BreakdownSection(breakdown.breakdown)
                    BreakdownState.NothingSent -> Unit
                }
            }
            GroupDivider(inset = 0.dp)
            ThisChat(tokens)
            GroupDivider(inset = 0.dp)
            CardGroup {
                ListRow(
                    title = stringResource(R.string.chat_sent_title),
                    subtitle = stringResource(R.string.chat_tokens_sent_subtitle),
                    onClick = actions.onShowSent,
                    leading = { IconTile(LocusIcons.Code) },
                    trailing = { RowChevron() },
                )
            }
        }
    }
}

/** The context sheet's subtitle: the provider, and the chat's model named as the composer's pill names it ([composerModelName]). */
internal fun contextSheetSubtitle(provider: ChatProvider, controls: ChatControls): String {
    val model = composerModelName(controls.takeIf { it.model.isNotBlank() } ?: controls.copy(model = provider.model), provider)
    return if (model == provider.name) model else "${provider.name} · $model"
}

/**
 * How full the window is: the chat's latest reported count (prompt and reply, as the header's meter shows it), or,
 * with none reported, the last request's estimate. With the window unknown, the link to set it in Models.
 */
@Composable
private fun ContextTotal(tokens: ChatTokens, ready: ContextBreakdown?, onDismiss: () -> Unit) {
    // One column, spaced as the sheet's own, so the section is one piece of content.
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        val estimated = tokens.context <= 0 && ready != null
        val count = if (estimated) ready?.total ?: 0 else tokens.context
        val window = tokens.window ?: ready?.window
        val fraction = window?.takeIf { it > 0 }?.let { (count.toFloat() / it).coerceIn(0f, 1f) }
        SupportingText(stringResource(if (estimated && ready?.reported == false) R.string.chat_context_in_context_estimate else R.string.chat_tokens_in_context), style = LocusType.label)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(compactCount(count.toLong()), style = LocusType.figure)
            SupportingText(
                window?.let { stringResource(R.string.chat_tokens_of_window, compactCount(it.toLong())) } ?: stringResource(R.string.chat_tokens_unit),
                Modifier.padding(start = Spacing.xs, bottom = Spacing.xs),
                style = LocusType.rowSupporting,
            )
        }
        if (fraction != null) {
            Meter(fraction, size = MeterSize.Medium, contentDescription = stringResource(R.string.chat_tokens_used_description))
            SupportingText(
                if (fraction >= NEARLY_FULL) stringResource(R.string.chat_tokens_nearly_full)
                else stringResource(R.string.chat_tokens_percent_used, (fraction * PERCENT).toInt()),
            )
        } else {
            SettingsLink(SettingsDestination.Models, hint = stringResource(R.string.chat_tokens_unknown_window), beforeOpen = onDismiss)
        }
    }
}

/** The last request part by part: its total, a bar split by part, a row per part with its share, the cache, and how sure the numbers are. */
@Composable
private fun BreakdownSection(b: ContextBreakdown) {
    // One column, spaced as the sheet's own, so the section is one piece of content.
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        SupportingText(stringResource(R.string.chat_context_by_part), style = LocusType.label)
        Text(
            stringResource(if (b.reported) R.string.chat_context_request_reported else R.string.chat_context_request_estimate, exactCount(b.total.toLong())),
            style = LocusType.rowTitle,
        )
        if (b.sections.isNotEmpty()) {
            val colors = b.sections.map { sectionColor(it.section) }
            val parts = b.sections.map { stringResource(R.string.chat_context_row_description, sectionLabel(it.section), exactCount(it.tokens.toLong()), meterPercent(b.shareOf(it))) }
            val description = stringResource(R.string.chat_context_bar_description)
            SplitBar(
                b.sections.mapIndexed { i, s -> s.tokens to colors[i] },
                Modifier.padding(vertical = Spacing.xs).clearAndSetSemantics {
                    contentDescription = description
                    stateDescription = parts.joinToString("; ")
                },
                size = MeterSize.Medium,
            )
            b.sections.forEachIndexed { i, s -> BreakdownRow(s, b.shareOf(s), colors[i], parts[i]) }
        }
        if (b.cached > 0) {
            val share = ((b.cachedShare ?: 0f) * PERCENT).roundToInt()
            TokenStat(stringResource(if (b.onDevice) R.string.chat_context_reused else R.string.chat_context_cached), b.cached.toLong(), note = stringResource(R.string.chat_context_cached_note, share))
        }
        if (b.deferredTools > 0) SupportingText(pluralStringResource(R.plurals.chat_context_deferred, b.deferredTools, b.deferredTools))
        SupportingText(stringResource(if (b.reported) R.string.chat_context_split_note else R.string.chat_context_estimate_note))
    }
}

/** One part: its colour in the bar, its name, its tokens and share. TalkBack reads it as one line ([description]). */
@Composable
private fun BreakdownRow(share: ContextBreakdown.Share, fraction: Float, color: Color, description: String) {
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = description }, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.padding(end = Spacing.sm).size(IconSize.dot).background(color, CircleShape))
        val percent = (fraction * PERCENT).roundToInt()
        TokenStat(
            sectionLabel(share.section),
            share.tokens.toLong(),
            Modifier.weight(1f),
            note = if (percent < 1) stringResource(R.string.chat_context_share_small) else stringResource(R.string.chat_context_share, percent),
        )
    }
}

/** This chat's totals over every request, and the latest requests' cache use. */
@Composable
private fun ThisChat(tokens: ChatTokens) {
    // One column, spaced as the sheet's own, so the section is one piece of content.
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        SupportingText(stringResource(R.string.chat_tokens_this_chat), style = LocusType.label)
        TokenStat(stringResource(R.string.chat_tokens_requests), tokens.requests.toLong())
        TokenStat(
            stringResource(R.string.chat_tokens_in),
            tokens.totalInput,
            note = tokens.totalCached.takeIf { it > 0 && tokens.totalInput > 0 }?.let { stringResource(R.string.chat_tokens_from_cache, it * PERCENT / tokens.totalInput) },
        )
        TokenStat(stringResource(R.string.chat_tokens_out), tokens.totalOutput)
        if (tokens.totalCacheWritten > 0) {
            TokenStat(
                stringResource(R.string.chat_tokens_written),
                tokens.totalCacheWritten,
                // Google reports no cache writes for Gemini 4: Locus estimates them from the prompt size.
                note = if (tokens.writesEstimated) stringResource(R.string.chat_tokens_written_estimated) else null,
            )
        }
        // Per request: a warm cache reads most of the prompt and writes only the newest messages.
        if (tokens.recentSteps.any { it.read > 0 || it.written > 0 }) {
            SupportingText(stringResource(R.string.chat_tokens_cache_latest), style = LocusType.label)
            tokens.recentSteps.forEach { s ->
                SupportingText(
                    stringResource(R.string.chat_tokens_step, s.number, compactCount(s.input.toLong()), compactCount(s.read.toLong()), compactCount(s.written.toLong())) +
                        if (s.written1h > 0) " (" + stringResource(R.string.chat_tokens_step_hour, compactCount(s.written1h.toLong())) + ")" else "",
                    style = LocusType.mono,
                )
            }
        }
    }
}

@Composable
internal fun TokenStat(label: String, value: Long, modifier: Modifier = Modifier, note: String? = null) {
    // The note sits under the label, not between label and figure: beside them, at 200% font it
    // squeezed the label to a letter a line and ran into the figure.
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = Spacing.sm)) {
            Text(label, style = LocusType.rowTitle)
            if (note != null) SupportingText(note)
        }
        Text(exactCount(value), style = LocusType.rowTitle.copy(fontFamily = LocusType.mono.fontFamily))
    }
}

/** One format for every exact count on the sheet, with the app's language's separators. */
@Composable
private fun exactCount(value: Long): String = java.text.NumberFormat.getIntegerInstance(LocalResources.current.configuration.locales[0]).format(value)

@Composable
private fun sectionLabel(section: Section): String = stringResource(
    when (section) {
        Section.SYSTEM -> R.string.chat_context_section_system
        Section.TOOLS -> R.string.chat_context_section_tools
        Section.MEMORY -> R.string.chat_context_section_memory
        Section.SKILLS -> R.string.chat_context_section_skills
        Section.PROJECT -> R.string.chat_context_section_project
        Section.INSTRUCTIONS -> R.string.chat_context_section_instructions
        Section.HISTORY -> R.string.chat_context_section_history
        Section.TOOL_RESULTS -> R.string.chat_context_section_tool_results
    },
)

/** Each part's colour, from the theme and the category accents (memory keeps Memory's, connectors Connector's). */
@Composable
private fun sectionColor(section: Section): Color = when (section) {
    Section.SYSTEM -> MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.series)
    Section.TOOLS -> Accent.Linux.color()
    Section.MEMORY -> Accent.Memory.color()
    Section.SKILLS -> Accent.Connector.color()
    Section.PROJECT -> Accent.Web.color()
    Section.INSTRUCTIONS -> Accent.Device.color()
    Section.HISTORY -> MaterialTheme.colorScheme.primary
    Section.TOOL_RESULTS -> Accent.Files.color()
}

/** From here the sheet says the context is nearly full, as the header's meter turns to caution. */
private const val NEARLY_FULL = 0.8f
private const val PERCENT = 100
