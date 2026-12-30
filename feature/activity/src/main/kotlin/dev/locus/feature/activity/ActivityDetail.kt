package dev.locus.feature.activity

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.AccentTile
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.accentFor
import dev.locus.core.designsystem.asString
import dev.locus.core.designsystem.durationLabel
import dev.locus.core.designsystem.localizedToolLabel
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import java.text.DateFormat
import java.util.Date
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** One call in full: what it was given, what came back, and who decided. */
@Composable
internal fun DetailSheet(entry: AuditEntry, chat: RunChat, onDismiss: () -> Unit, onOpenChat: (() -> Unit)?) {
    val startedAt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM).format(Date(entry.startedAt))
    LocusSheet(
        title = localizedToolLabel(entry.toolName, entry.argumentsJson, done = !entry.isError && !entry.refused),
        onDismiss = onDismiss,
        subtitle = stringResource(R.string.activity_detail_subtitle, startedAt, durationLabel(entry.finishedAt - entry.startedAt).trim()),
        action = if (onOpenChat != null) stringResource(R.string.activity_detail_open_chat) else null,
        onAction = onOpenChat,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val (accent, icon) = accentFor(entry.toolName)
            AccentTile(accent, icon, size = IconSize.large)
            SupportingText(entry.toolName, Modifier.weight(1f).padding(horizontal = Spacing.sm), style = LocusType.mono)
            LocusChip(stringResource(decisionText(entry)), tone = decisionPill(entry)?.second ?: Tone.Neutral)
        }
        SupportingText(stringResource(R.string.activity_detail_in_chat, chat.title.asString()), style = LocusType.rowSupporting)
        CodeBlock(stringResource(R.string.activity_detail_arguments), pretty(entry.argumentsJson))
        CodeBlock(
            stringResource(if (entry.failed) R.string.activity_detail_error else R.string.activity_detail_result),
            pretty(entry.resultPreview).ifBlank { stringResource(R.string.activity_detail_empty) },
        )
    }
}

@Composable
private fun CodeBlock(label: String, text: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        SupportingText(label, style = LocusType.label)
        SelectionContainer {
            Text(
                text,
                Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = Emphasis.subtleFill), MaterialTheme.shapes.small)
                    .padding(Spacing.sm),
                style = LocusType.code,
            )
        }
    }
}

/** Indented JSON when [raw] is JSON, otherwise [raw] as it is. */
private fun pretty(raw: String): String {
    val t = raw.trim()
    if (!(t.startsWith("{") || t.startsWith("["))) return raw
    return runCatching {
        when (val v = JSONTokener(t).nextValue()) {
            is JSONObject -> v.toString(2)
            is JSONArray -> v.toString(2)
            else -> raw
        }.replace("\\/", "/") // org.json escapes slashes, which makes paths and URLs hard to read
    }.getOrDefault(raw)
}

/** Automatic successes are the norm and get no pill; everything else says what happened. */
internal fun decisionPill(entry: AuditEntry): Pair<Int, Tone>? = when (entry.decision) {
    ApprovalDecision.AUTO_ALLOWED -> if (entry.isError) R.string.activity_decision_failed to Tone.Critical else null
    ApprovalDecision.USER_APPROVED -> if (entry.isError) R.string.activity_decision_failed to Tone.Critical else R.string.activity_decision_approved to Tone.Brand
    ApprovalDecision.REVIEWER_ALLOWED -> if (entry.isError) R.string.activity_decision_failed to Tone.Critical else R.string.activity_decision_reviewer_allowed to Tone.Neutral
    ApprovalDecision.REMEMBERED_ALLOWED -> if (entry.isError) R.string.activity_decision_failed to Tone.Critical else R.string.activity_decision_remembered_allowed to Tone.Neutral
    ApprovalDecision.USER_DENIED -> R.string.activity_decision_declined to Tone.Caution
    ApprovalDecision.POLICY_DENIED -> R.string.activity_decision_blocked to Tone.Caution
    ApprovalDecision.REVIEWER_DENIED -> R.string.activity_decision_reviewer_blocked to Tone.Caution
    ApprovalDecision.INVALID_INPUT -> R.string.activity_decision_invalid to Tone.Critical
    // An unattended run's call waiting in Needs you (docs/design/needs-you.md).
    ApprovalDecision.PROPOSED -> R.string.activity_decision_proposed to Tone.Caution
}

/** The full decision for the detail sheet, including the quiet automatic case. */
@StringRes
private fun decisionText(entry: AuditEntry): Int = decisionPill(entry)?.first ?: R.string.activity_decision_automatic
