package dev.locus.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.text.style.TextAlign
import dev.locus.core.designsystem.Emphasis
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.UserBubbleShape
import dev.locus.core.designsystem.inTranscript

/**
 * A message the user sent while the agent worked, waiting to go (a Locus chat's and a coding agent's): dimmed, with
 * [label] saying when it goes, and its [actions] until then. [editing]: it's being changed in the composer.
 * [description]: TalkBack reads the bubble as one node with that, its actions as custom actions; null leaves the text
 * and buttons as they are. [actionsBelow]: the label on a line of its own, the buttons under it (wrapping when they
 * don't fit), for more than two; else beside the label. [attachments] draws what goes with it, above the text.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QueuedBubble(
    text: String,
    label: String,
    editing: Boolean,
    actions: List<QueuedAction>,
    modifier: Modifier = Modifier,
    description: String? = null,
    actionsBelow: Boolean = false,
    attachments: @Composable () -> Unit = {},
) {
    val merged = if (description == null) {
        modifier
    } else {
        modifier.clearAndSetSemantics {
            contentDescription = description
            customActions = actions.map { a -> CustomAccessibilityAction(a.label) { a.onClick(); true } }
        }
    }
    Column(merged.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        attachments()
        if (text.isNotBlank()) {
            Surface(
                // Not in the chat yet: dimmer than a sent message.
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = Emphasis.disabled),
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shape = UserBubbleShape,
                // The message being edited has the full accent for its outline; the others the tone outline's level.
                border = BorderStroke(
                    Stroke.regular,
                    MaterialTheme.colorScheme.primary.let { if (editing) it else it.copy(alpha = Emphasis.toneOutline) },
                ),
                modifier = Modifier.widthIn(max = Sizes.readable),
            ) {
                Text(text, Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md), style = LocusType.rowTitle.inTranscript())
            }
        }
        if (actionsBelow) {
            SupportingText(label, style = LocusType.supporting, textAlign = TextAlign.End)
            FlowRow(horizontalArrangement = Arrangement.End, itemVerticalAlignment = Alignment.CenterVertically) {
                actions.forEach { a -> TextButton(onClick = a.onClick) { Text(a.label) } }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // The label wraps; the buttons keep their natural width.
                SupportingText(label, Modifier.weight(1f, fill = false), style = LocusType.supporting)
                actions.forEach { a -> TextButton(onClick = a.onClick) { Text(a.label) } }
            }
        }
    }
}

/** One button under a queued message (Edit, Cancel, Send now…); with TalkBack on a bubble read as one, a custom action. */
@Immutable
internal class QueuedAction(val label: String, val onClick: () -> Unit)
