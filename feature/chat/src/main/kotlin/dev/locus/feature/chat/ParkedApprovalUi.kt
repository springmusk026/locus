package dev.locus.feature.chat

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.data.agent.ParkedApproval
import dev.locus.core.ui.ApprovalCard

/**
 * The chat's approval card in the dock (docs/design/approvals-waiting.md). A card whose run parked says so ("Parked —
 * waiting for your approval", until when it waits) and offers Dismiss beside its answers; Allow, Deny and Deny with a
 * reason answer it as any card, and resume the task. Once it expired, the card stays, unanswerable, until dismissed.
 */
@Composable
internal fun DockApprovalCard(
    pending: ApprovalRequest?,
    parked: ParkedApproval?,
    onAnswer: (String, Boolean) -> Unit,
    onRemember: (String, ApprovalAnswer) -> Unit,
    onDenyWithReason: ((String, String) -> Unit)?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = @Composable { TextButton(onClick = onDismiss) { Text(stringResource(R.string.chat_needs_you_dismiss)) } }
    when {
        pending != null && parked != null && !parked.expired && pending.key == parked.request.key -> ApprovalCard(
            pending, onAnswer, onRemember, modifier,
            title = stringResource(R.string.chat_parked_title),
            byline = stringResource(R.string.chat_parked_byline, expiryDate(parked.expiresAt)),
            footer = dismiss,
            onDenyWithReason = onDenyWithReason,
            diffHighlighter = ChatDiffHighlighter,
        )
        pending != null -> ApprovalCard(pending, onAnswer, onRemember, modifier, onDenyWithReason = onDenyWithReason, diffHighlighter = ChatDiffHighlighter)
        parked?.expired == true -> ApprovalCard(
            parked.request,
            onAnswer = { _, _ -> },
            onRemember = { _, _ -> },
            modifier = modifier,
            title = stringResource(R.string.chat_parked_expired_title),
            byline = stringResource(R.string.chat_parked_expired_byline),
            answerable = false,
            outlined = false,
            bringIntoView = false,
            footer = dismiss,
        )
    }
}

/** "Dec 24, 3:12 PM", in the user's locale: when a parked card expires. */
@Composable
private fun expiryDate(millis: Long): String = android.text.format.DateUtils.formatDateTime(
    LocalContext.current, millis,
    android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_ABBREV_MONTH,
)
