package dev.locus.feature.chat

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.agent.HalfReply
import dev.locus.core.designsystem.ActionRow
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusLine
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.rememberCopyFeedback
import kotlinx.coroutines.launch

/**
 * A reply that stopped before it was finished, where the reply would be, or the earlier text of one that is being
 * written again, above the new one (docs/design/half-replies.md). It's no message: no Quote, no branch, no read aloud.
 */
@Composable
internal fun HalfReplyRow(half: HalfReply) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        if (half.replaced) {
            StatusLine(stringResource(R.string.chat_half_replaced), Tone.Neutral)
            ThoughtMarkdown(half.text)
        } else {
            StatusLine(stringResource(R.string.chat_half_unfinished), Tone.Caution)
            AssistantMarkdown(half.text)
            SupportingText(stringResource(R.string.chat_half_unfinished_note))
            ActionRow { CopyHalf(half.text) }
        }
    }
}

@Composable
private fun CopyHalf(text: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copied = rememberCopyFeedback()
    TextButton(
        onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Locus", text)))
                copied.copied()
            }
        },
    ) { Text(stringResource(R.string.chat_screen_copy)) }
}

/** The half reply to show beside the [live] text: none once the new text says all of it again. */
internal fun halfBeside(half: HalfReply?, live: String): HalfReply? = half?.takeUnless { it.replaced && live.startsWith(it.text) }

/** The [live] text to show beside [half]: none while it only repeats the start of it, so no words show twice. */
internal fun liveBeside(half: HalfReply?, live: String): String = if (half != null && half.text.startsWith(live) && halfBeside(half, live) != null) "" else live
