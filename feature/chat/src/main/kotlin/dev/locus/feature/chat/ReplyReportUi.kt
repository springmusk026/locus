package dev.locus.feature.chat

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.report.ReportTarget
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SheetFor
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText

/**
 * Report and hide for the replies under [content]: provides [LocalReplyReporting] and shows the sheet.
 * A screen that offers reporting wraps its transcript in this.
 */
@Composable
internal fun ReplyReportHost(reporting: ReplyReporting, sheet: ReportSheetState?, actions: ReportActions, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalReplyReporting provides reporting) {
        content()
        SheetFor(sheet) { ReportSheet(it, actions) }
    }
}

/**
 * What a reply row knows for a report: its id, the model that wrote it, and the message it answered
 * (read only when Report is tapped).
 */
internal class ReplyRef(val replyId: String, val model: String, val prompt: () -> String?) {
    fun target(conversationId: String, reply: String) = ReportTarget(conversationId, replyId, reply, prompt(), model)
}

/**
 * The model a report names: the one saved with the reply, or "unknown". Never the chat's current
 * model, which may not be the one that wrote it.
 */
internal fun reportedModel(saved: String?): String = saved?.trim()?.ifEmpty { null } ?: UNKNOWN_MODEL

internal const val UNKNOWN_MODEL = "unknown"

/** The user's message the reply [replyKey] answered: the last one before it in [items]; null when that has no words of theirs. */
internal fun promptBefore(items: List<ChatItem>, replyKey: String): String? {
    val at = items.indexOfFirst { it.key == replyKey }
    if (at < 0) return null
    return items.subList(0, at).lastOrNull { it is ChatItem.User }?.let { (it as ChatItem.User).typed.ifBlank { null } }
}

/** A reply the user hid: one quiet line with Show, so hiding is never a loss. */
@Composable
internal fun HiddenReplyRow(onShow: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            LocusIcons.EyeOff, contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = Spacing.sm).size(IconSize.small),
        )
        SupportingText(stringResource(R.string.chat_reply_hidden), Modifier.weight(1f), style = LocusType.rowSupporting)
        TextButton(onClick = onShow, modifier = Modifier.heightIn(min = Sizes.touchTarget)) { Text(stringResource(R.string.chat_reply_show)) }
    }
}
