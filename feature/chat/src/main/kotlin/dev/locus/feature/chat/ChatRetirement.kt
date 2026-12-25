package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.repository.RetirementNotices
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.retirementLabelText
import dev.locus.core.designsystem.retirementNoticeText
import dev.locus.core.model.ModelRetirements
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.RetirementStatus
import dev.locus.core.ui.RetirementWarning
import java.time.Instant

/**
 * The chat's model within [ModelRetirements.NOTICE] of its retirement day or past it (docs/design/model-retirements.md),
 * for the dock's banner: what to call it and its replacement (null when its maker names none), and the provider the
 * replacement is picked on.
 */
data class ChatRetirementNotice(
    val providerId: String,
    val model: String,
    val status: RetirementStatus,
    val modelName: String,
    val replacementName: String?,
) {
    val replacement: String? get() = status.retirement.replacement
}

/**
 * [model] of [provider] as [conversationId]'s banner shows it at [now], or null: not retiring there, not near its
 * day yet, or dismissed for this chat in this phase ([dismissed] holds [RetirementNotices.key]s). [name] names a model.
 */
internal fun chatRetirementNotice(
    conversationId: String,
    provider: ProviderConfig?,
    model: String,
    now: Instant,
    dismissed: Set<String>,
    name: (String) -> String,
): ChatRetirementNotice? {
    val known = provider?.takeIf { model.isNotBlank() } ?: return null
    return ModelRetirements.status(known, now, model)
        ?.takeIf { it.warn && RetirementNotices.key(conversationId, model, it.phase) !in dismissed }
        ?.let { ChatRetirementNotice(known.id, model, it, name(model), it.retirement.replacement?.let(name)) }
}

/** The banner and what its buttons do: "Switch to" picks the replacement as the model sheet does; Dismiss hides it for this chat and phase. */
class RetirementDock(val notice: ChatRetirementNotice, val onSwitch: () -> Unit, val onDismiss: () -> Unit)

internal fun retirementDock(notice: ChatRetirementNotice?, viewModel: ChatViewModel): RetirementDock? =
    notice?.let { n -> RetirementDock(n, onSwitch = { viewModel.switchRetiredModel(n) }, onDismiss = { viewModel.dismissRetirement(n) }) }

/** Whether one of the run's own banners shows: an error, a notice, an interrupted run, unsent messages or "no reply". */
internal fun runBannerShown(state: ChatUiState, noReply: Boolean = endsWithoutReply(state)): Boolean {
    val run = state.run
    val stopped = !run.running && (run.interrupted || run.queued.isNotEmpty())
    return noReply || stopped || run.error != null || run.notice != null
}

/** [RetirementBanner], only when no banner of the run's shows: it never takes the place of an error. */
@Composable
internal fun RetirementBannerUnlessRunBanner(state: ChatUiState, noReply: Boolean, dock: RetirementDock?, modifier: Modifier = Modifier, onChooseModel: () -> Unit = {}) {
    if (dock != null && !runBannerShown(state, noReply)) RetirementBanner(dock, modifier, onChooseModel)
}

/**
 * The dock's banner for a retiring or switched-off model. Nothing changes until "Switch to" is tapped; without a
 * replacement to switch to, "Switch model" opens the model sheet ([onChooseModel]).
 */
@Composable
internal fun RetirementBanner(dock: RetirementDock, modifier: Modifier = Modifier, onChooseModel: () -> Unit = {}) {
    val n = dock.notice
    if (n.replacementName == null) {
        Banner(retirementNoticeText(LocalResources.current, n.status, n.modelName, null), Tone.Caution, modifier, actionsBelow = true, onDismiss = dock.onDismiss) {
            TextButton(onClick = onChooseModel) { Text(stringResource(R.string.chat_screen_switch_model)) }
        }
        return
    }
    RetirementWarning(
        retirementNoticeText(LocalResources.current, n.status, n.modelName, n.replacementName),
        n.replacementName,
        onSwitch = dock.onSwitch,
        modifier = modifier,
        onDismiss = dock.onDismiss,
    )
}

/**
 * A model row's meta slot: its retirement label ("Retiring 14 Jan 2027", "Switched off", "Being retired") in a
 * caution chip, above [other] (the pinned row's thinking chip at a large font); null when there's neither.
 */
internal fun retirementMeta(row: PickerRow, other: (@Composable () -> Unit)? = null): (@Composable () -> Unit)? {
    val label = row.retirement ?: return other
    return {
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            LocusChip(retirementLabelText(label), tone = Tone.Caution)
            other?.invoke()
        }
    }
}
