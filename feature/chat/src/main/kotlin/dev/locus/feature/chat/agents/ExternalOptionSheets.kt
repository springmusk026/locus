package dev.locus.feature.chat.agents

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.locus.core.data.acp.AcpConfigOption
import dev.locus.core.data.acp.AcpModes
import dev.locus.core.data.acp.AcpSessionInfo
import dev.locus.core.data.acp.ExternalUsage
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Meter
import dev.locus.core.designsystem.MeterSize
import dev.locus.core.designsystem.RowChevron
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.compactCount
import dev.locus.core.designsystem.moneyAmount
import dev.locus.feature.chat.EffortRow
import dev.locus.core.ui.UsageLink
import dev.locus.core.ui.UsageTarget
import dev.locus.feature.chat.R
import dev.locus.feature.chat.SheetRow
import dev.locus.feature.chat.attachShot
import dev.locus.feature.chat.takePhoto

/**
 * The + sheet of an agent's chat, as the normal chat's: pictures from the phone or the camera (when the agent
 * takes pictures) and the saved prompts, then the agent's other options: switches, and the selects that aren't in the bar.
 */
@Composable
internal fun ExternalMoreSheet(
    options: List<AcpConfigOption>,
    /** False where nothing can be attached (the chat offers no attaching at all). */
    pictures: Boolean,
    onAttach: (List<Uri>) -> Unit,
    onOption: (AcpConfigOption) -> Unit,
    onToggle: (AcpConfigOption, Boolean) -> Unit,
    onDismiss: () -> Unit,
    /** Voice mode, first, as in a Locus chat; null where speech recognition isn't available. */
    onVoiceMode: (() -> Unit)? = null,
    /** Opens the saved prompts to pick from; null where they aren't offered. */
    onPrompts: (() -> Unit)? = null,
) {
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS)) { onDismiss(); onAttach(it) }
    // Any file, as in a Locus chat: the agent gets a picture as a picture when it takes those, else a copy it reads.
    val documents = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { onDismiss(); onAttach(it) }
    val context = LocalContext.current
    val shot = rememberSaveable { mutableStateOf<String?>(null) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved -> onDismiss(); attachShot(context, saved, shot, onAttach) }
    LocusSheet(title = stringResource(R.string.chat_composer_options), onDismiss = onDismiss) {
        if (onVoiceMode != null) {
            CardGroup {
                SheetRow(LocusIcons.Mic, stringResource(R.string.chat_composer_voice_mode), stringResource(R.string.external_voice_mode_hint), onClick = onVoiceMode)
            }
        }
        if (pictures) {
            CardGroup {
                SheetRow(LocusIcons.Image, stringResource(R.string.chat_composer_photos), stringResource(R.string.chat_composer_photos_hint), onClick = {
                    photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                })
                GroupDivider(inset = Insets.iconRow)
                SheetRow(LocusIcons.Camera, stringResource(R.string.chat_composer_camera), stringResource(R.string.chat_composer_camera_hint), onClick = { takePhoto(context, shot, camera) })
                GroupDivider(inset = Insets.iconRow)
                SheetRow(LocusIcons.File, stringResource(R.string.chat_composer_files), stringResource(R.string.external_files_hint), onClick = { documents.launch(arrayOf("*/*")) })
                if (onPrompts != null) {
                    GroupDivider(inset = Insets.iconRow)
                    PromptsRow(onPrompts)
                }
            }
        } else if (onPrompts != null) {
            CardGroup { PromptsRow(onPrompts) }
        }
        if (options.isNotEmpty()) {
            CardGroup {
                options.forEachIndexed { i, o ->
                    if (i > 0) GroupDivider(inset = Insets.iconRow)
                    if (o.boolean) {
                        SwitchRow(title = o.name, checked = o.on, onCheckedChange = { onToggle(o, it) }, subtitle = o.description, icon = LocusIcons.Settings)
                    } else {
                        SheetRow(LocusIcons.Settings, o.name, o.currentName, onClick = { onOption(o) }) { RowChevron() }
                    }
                }
            }
            SectionNote(stringResource(R.string.external_options_note))
        }
    }
}

/** Insert a prompt, as in a Locus chat's + sheet. */
@Composable
private fun PromptsRow(onClick: () -> Unit) =
    SheetRow(LocusIcons.Prompt, stringResource(R.string.chat_composer_prompts), stringResource(R.string.chat_composer_prompts_hint), onClick = onClick)

/** One of the agent's options: its choices in the look of the normal chat's thinking and mode sheets, grouped as the agent groups them; [note]: Locus's own words about them. */
@Composable
internal fun OptionSheet(option: AcpConfigOption, onPick: (String) -> Unit, onDismiss: () -> Unit, note: String? = null) {
    LocusSheet(title = option.name, subtitle = option.description, onDismiss = onDismiss) {
        option.choices.groupBy { it.group }.forEach { (group, choices) ->
            if (group != null) SupportingText(group, style = LocusType.label)
            LocusCard(contentPadding = PaddingValues(0.dp)) {
                choices.forEachIndexed { i, c ->
                    if (i > 0) GroupDivider(inset = Spacing.md)
                    EffortRow(c.name, c.description, selected = c.value == option.current) { onPick(c.value) }
                }
            }
        }
        if (note != null) SectionNote(note)
        SectionNote(stringResource(R.string.external_options_note))
    }
}

/** The agent's modes (Ask, Code, Architect…), in the same look: the one picked applies from the next message. */
@Composable
internal fun ExternalModeSheet(modes: AcpModes, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    LocusSheet(title = stringResource(R.string.external_mode_title), onDismiss = onDismiss) {
        LocusCard(contentPadding = PaddingValues(0.dp)) {
            modes.available.forEachIndexed { i, m ->
                if (i > 0) GroupDivider(inset = Spacing.md)
                EffortRow(m.name, m.description, selected = m.id == modes.current) { onPick(m.id) }
            }
        }
    }
}

/**
 * The agent's earlier sessions in this folder (session/list): loading, the list with More, none, or why not. [onDelete]:
 * each row offers Delete (session/delete, asked first), where the agent can; null where it can't. [deleteAsking]: the
 * session whose Delete is being asked about as the sheet opens (previews).
 */
@Composable
internal fun SessionsSheet(
    agentName: String,
    state: SessionsUi,
    onOpen: (AcpSessionInfo) -> Unit,
    onMore: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onDelete: ((AcpSessionInfo) -> Unit)? = null,
    deleteAsking: String? = null,
) {
    LocusSheet(title = stringResource(R.string.external_sessions_title), subtitle = stringResource(R.string.external_sessions_subtitle, agentName), onDismiss = onDismiss) {
        when (state) {
            SessionsUi.Loading -> LoadingState(Modifier.fillMaxWidth().heightIn(min = Sizes.inlineScroll), delayMs = 0)
            is SessionsUi.Failed -> ErrorState(stringResource(R.string.external_sessions_failed), state.message, onRetry = onRetry, modifier = Modifier.heightIn(min = Sizes.inlineScroll))
            is SessionsUi.Loaded -> if (state.sessions.isEmpty() && !state.refreshing) {
                EmptyState(stringResource(R.string.external_sessions_empty_title), stringResource(R.string.external_sessions_empty_body, agentName), Modifier.heightIn(min = Sizes.inlineScroll), icon = LocusIcons.Chats)
            } else {
                RefreshLine(state, onRetry)
                SessionRows(agentName, state, onOpen, onDelete, deleteAsking)
                if (state.next != null) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        if (state.loadingMore) InlineSpinner() else TextButton(onClick = onMore) { Text(stringResource(R.string.external_sessions_more)) }
                    }
                }
                SectionNote(stringResource(R.string.external_sessions_note))
            }
        }
    }
}

/** An ISO-8601 time as the phone shows dates and times; the text as it is when it can't be read. */
internal fun sessionTime(iso: String): String = runCatching {
    val instant = java.time.Instant.parse(iso)
    java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.SHORT)
        .withZone(java.time.ZoneId.systemDefault()).format(instant)
}.getOrDefault(iso)

/** The usage sheet's plan section: what to show ([view], null: none), the time it's measured from, and this chat's credits. */
internal data class UsagePlan(val view: QuotaView? = null, val now: Long = System.currentTimeMillis(), val chatCredits: Double? = null)

/**
 * What the agent last said about its context window (usage_update) and, when it gave one, the session's cost; then
 * its plan quota ([plan], docs/design/external-agents.md, "Plan quota"). [usage] null: the agent hasn't reported its
 * context yet, and the sheet is the plan alone.
 */
@Composable
internal fun UsageSheet(
    agentName: String,
    usage: ExternalUsage?,
    onDismiss: () -> Unit,
    plan: UsagePlan = UsagePlan(),
    onRefreshQuota: () -> Unit = {},
    onTerminal: (String) -> Unit = {},
    /** Opened with `/context`: says a split by part isn't available for coding agents. */
    noSplit: Boolean = false,
    /** Whose card Usage & limits opens on, from the link at the end; null: no link. */
    limits: UsageTarget? = null,
) {
    LocusSheet(title = stringResource(if (usage != null) R.string.chat_tokens_title else R.string.quota_open), subtitle = agentName, onDismiss = onDismiss) {
        if (usage != null) {
            ContextUsage(usage)
            SectionNote(stringResource(R.string.external_usage_note, agentName))
        }
        if (noSplit) SectionNote(stringResource(R.string.chat_context_external_note))
        val cost = usage?.cost
        if (cost != null) {
            GroupDivider(inset = 0.dp)
            Column {
                SupportingText(stringResource(R.string.external_usage_cost), style = LocusType.label)
                Text(formatCost(cost, usage.currency), style = LocusType.rowTitle)
            }
        }
        if (plan.view != null) {
            if (usage != null) GroupDivider(inset = 0.dp)
            PlanSection(agentName, plan.view, plan.now, onRefresh = onRefreshQuota, onTerminal = onTerminal, chatCredits = plan.chatCredits)
        }
        if (limits != null) UsageLink(limits, beforeOpen = onDismiss)
    }
}

/** `/context` in a coding agent's chat before the agent has reported its context (or a plan): only that. */
@Composable
internal fun NoUsageSheet(agentName: String, onDismiss: () -> Unit) {
    LocusSheet(title = stringResource(R.string.chat_tokens_title), subtitle = agentName, onDismiss = onDismiss) {
        SupportingText(stringResource(R.string.chat_context_external_none, agentName), style = LocusType.rowSupporting)
    }
}

@Composable
private fun ContextUsage(usage: ExternalUsage) {
    SupportingText(stringResource(R.string.chat_tokens_in_context), style = LocusType.label)
    Row(verticalAlignment = Alignment.Bottom) {
        Text(compactCount(usage.used), style = LocusType.figure)
        if (usage.size > 0) {
            SupportingText(
                stringResource(R.string.chat_tokens_of_window, compactCount(usage.size)),
                Modifier.padding(start = Spacing.xs, bottom = Spacing.xs),
                style = LocusType.rowSupporting,
            )
        }
    }
    usage.fraction?.let { fraction ->
        Meter(fraction, size = MeterSize.Medium, contentDescription = stringResource(R.string.chat_tokens_used_description))
        SupportingText(if (fraction >= NEARLY_FULL) stringResource(R.string.chat_tokens_nearly_full) else stringResource(R.string.chat_tokens_percent_used, (fraction * PERCENT).toInt()))
    }
}

/** How full the window is, 0..1; null when the agent gave no size. */
internal val ExternalUsage.fraction: Float? get() = if (size > 0) (used.toFloat() / size).coerceIn(0f, 1f) else null

internal fun formatCost(amount: Double, currency: String?): String = runCatching {
    moneyAmount(java.util.Locale.getDefault(), amount, currency ?: "USD")
}.getOrDefault(String.format(java.util.Locale.ROOT, "%.4f %s", amount, currency.orEmpty()).trim())

private const val NEARLY_FULL = 0.8f
private const val PERCENT = 100
private const val MAX_PHOTOS = 10
