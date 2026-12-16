package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.locus.core.data.report.ReportReason
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.CodeSurface
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.TextArea
import dev.locus.core.designsystem.Tone

/** Where a build without a report address sends people who want to tell the developer (docs/design/report-reply.md). */
internal const val REPORT_ISSUE_URL = "https://github.com/springmusk026/locus/issues/new"

/** Each reason's label. */
internal fun ReportReason.label(): Int = when (this) {
    ReportReason.OFFENSIVE -> R.string.chat_report_reason_offensive
    ReportReason.SEXUAL -> R.string.chat_report_reason_sexual
    ReportReason.VIOLENT -> R.string.chat_report_reason_violent
    ReportReason.HARASSMENT -> R.string.chat_report_reason_harassment
    ReportReason.MISINFORMATION -> R.string.chat_report_reason_misinformation
    ReportReason.OTHER -> R.string.chat_report_reason_other
}

/**
 * Report a reply (Play's AI-generated content policy): a reason, an optional note, "Include my message"
 * (off by default), a preview of exactly the body that's sent, Send with its states, and Hide this reply.
 * Without a report address (GitHub and F-Droid builds) it offers Hide and a link to a GitHub issue.
 */
@Composable
internal fun ReportSheet(state: ReportSheetState, actions: ReportActions) {
    LocusSheet(
        title = stringResource(R.string.chat_report_title),
        subtitle = when {
            !state.sendsReports -> stringResource(R.string.chat_report_subtitle_not_sent)
            state.send == ReportSend.Sent -> null
            else -> stringResource(R.string.chat_report_subtitle)
        },
        onDismiss = actions.close,
        dismissible = state.send != ReportSend.Sending,
    ) {
        if (!state.sendsReports) NotSentBody(state, actions)
        else if (state.send == ReportSend.Sent) SentBody(state, actions)
        else ReportForm(state, actions)
    }
}

/** The sheet's body as one column, spaced like the sheet's own. */
@Composable
private fun SheetBody(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.md), content = content)
}

@Composable
private fun ReportForm(state: ReportSheetState, actions: ReportActions) = SheetBody {
    val enabled = state.editable
    SectionLabel(stringResource(R.string.chat_report_reason_label))
    ChipFlow {
        ReportReason.entries.forEach { r ->
            LocusChip(
                stringResource(r.label()),
                variant = ChipVariant.Filter,
                selected = state.reason == r,
                enabled = enabled,
                onClick = { actions.pick(r) },
            )
        }
    }
    SectionLabel(stringResource(R.string.chat_report_note_label))
    LocusCard {
        TextArea(state.note, actions.note, placeholder = stringResource(R.string.chat_report_note_hint), enabled = enabled)
    }
    if (state.target.prompt != null) {
        dev.locus.core.designsystem.CardGroup {
            SwitchRow(
            title = stringResource(R.string.chat_report_include_prompt),
            subtitle = stringResource(R.string.chat_report_include_prompt_subtitle),
            checked = state.includePrompt,
            onCheckedChange = actions.includePrompt,
            enabled = enabled,
            )
        }
    }
    ReportPreview(state.preview)
    SendRow(state, actions)
    HideButton(state, actions, enabled = state.send != ReportSend.Sending)
}

/** Exactly the body that's sent, or a hint to pick a reason first. */
@Composable
private fun ReportPreview(preview: String?) = SheetBody {
    SectionLabel(stringResource(R.string.chat_report_preview_label))
    SupportingText(stringResource(R.string.chat_report_preview_note), style = LocusType.rowSupporting)
    if (preview == null) {
        SupportingText(stringResource(R.string.chat_report_preview_pick_reason), style = LocusType.rowSupporting)
    } else {
        CodeSurface(Modifier.fillMaxWidth()) {
            Text(
                preview,
                // Wrapped, so every word of what's sent can be read without scrolling sideways.
                Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()).padding(Spacing.md), // design-exception: the preview box's cap, so a long reply scrolls inside it
                style = LocusType.code,
            )
        }
    }
}

/** Failed or offline, then Send (Sending…, Try again). */
@Composable
private fun SendRow(state: ReportSheetState, actions: ReportActions) = SheetBody {
    when (state.send) {
        ReportSend.Failed -> Banner(
            text = state.failedStatus?.let { stringResource(R.string.chat_report_failed_status, it) } ?: stringResource(R.string.chat_report_failed),
            tone = Tone.Critical,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        ReportSend.Offline -> Banner(
            text = stringResource(R.string.chat_report_offline),
            tone = Tone.Caution,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        else -> Unit
    }
    Button(
        onClick = actions.send,
        enabled = state.canSend,
        modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget),
    ) {
        if (state.send == ReportSend.Sending) InlineSpinner(Modifier.padding(end = Spacing.sm), size = IconSize.small)
        Text(
            stringResource(
                when (state.send) {
                    ReportSend.Sending -> R.string.chat_report_sending
                    ReportSend.Failed, ReportSend.Offline -> R.string.chat_report_try_again
                    else -> R.string.chat_report_send
                },
            ),
            style = LocusType.label,
        )
    }
}

@Composable
private fun SentBody(state: ReportSheetState, actions: ReportActions) = SheetBody {
    Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        StatusLine(stringResource(R.string.chat_report_sent), Tone.Live)
        SupportingText(stringResource(R.string.chat_report_sent_body), style = LocusType.rowSupporting)
    }
    HideButton(state, actions, enabled = true)
    TextButton(onClick = actions.close, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.chat_report_done)) }
}

@Composable
private fun NotSentBody(state: ReportSheetState, actions: ReportActions) = SheetBody {
    val uri = LocalUriHandler.current
    HideButton(state, actions, enabled = true)
    SupportingText(stringResource(R.string.chat_report_issue_note), style = LocusType.rowSupporting)
    TextButton(onClick = { uri.openUri(REPORT_ISSUE_URL) }, modifier = Modifier.heightIn(min = Sizes.touchTarget)) {
        Icon(LocusIcons.OpenExternal, contentDescription = null, modifier = Modifier.padding(end = Spacing.sm))
        Text(stringResource(R.string.chat_report_open_issue))
    }
}

/** Hide this reply, or Show it again once hidden: on this phone only, and reversible. */
@Composable
private fun HideButton(state: ReportSheetState, actions: ReportActions, enabled: Boolean) = SheetBody {
    OutlinedButton(
        onClick = { actions.hide(!state.hidden) },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = Sizes.touchTarget),
    ) {
        Icon(if (state.hidden) LocusIcons.Eye else LocusIcons.EyeOff, contentDescription = null, modifier = Modifier.padding(end = Spacing.sm))
        Text(stringResource(if (state.hidden) R.string.chat_report_show_reply else R.string.chat_report_hide_reply), style = LocusType.label)
    }
    if (state.hidden) SupportingText(stringResource(R.string.chat_report_hidden_note), style = LocusType.rowSupporting)
}
