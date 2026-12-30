package dev.locus.feature.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import dev.locus.core.designsystem.ButtonSpec
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.JoinedButtons
import dev.locus.core.designsystem.JoinedList
import dev.locus.core.designsystem.JoinedListScope
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.MainButton
import dev.locus.core.designsystem.Motion
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StateHeader
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.color
import dev.locus.core.designsystem.fill

/** The result as the first piece of what the run made; its colour comes in as the run ends, the chat's one such moment. */
internal fun JoinedListScope.result(head: ResultHead) = piece(
    color = { animateColorAsState((if (head.filled) head.result.tone else Tone.Neutral).fill(), Motion.standard(), label = "result").value },
) {
    val open = stringResource(R.string.chat_receipt_show_details)
    StateHeader(
        head.result.title,
        head.result.tone,
        Modifier
            .then(head.onOpen?.let { Modifier.clickable(role = Role.Button, onClickLabel = open, onClick = it) } ?: Modifier)
            .semantics(mergeDescendants = true) {
                heading()
                contentDescription = head.spoken
            }
            .padding(Spacing.lg),
        below = head.result.detail.ifEmpty { null },
        icon = head.result.icon,
    )
}

/** A run's result where no changed files stand under it: a surface when it did work ([loud]), else one quiet line. */
@Composable
internal fun ResultRow(head: ResultHead, loud: Boolean, modifier: Modifier = Modifier) {
    if (loud) JoinedList(modifier) { result(head) } else QuietResult(head, modifier)
}

@Composable
private fun QuietResult(head: ResultHead, modifier: Modifier = Modifier) {
    val open = stringResource(R.string.chat_receipt_show_details)
    Row(
        modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
            .then(head.onOpen?.let { Modifier.clickable(role = Role.Button, onClickLabel = open, onClick = it).heightIn(min = Sizes.touchTarget) } ?: Modifier)
            .semantics(mergeDescendants = true) { contentDescription = head.spoken },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(head.result.icon, contentDescription = null, tint = head.result.tone.color(), modifier = Modifier.size(IconSize.small))
        // Room at a large font for a workflow's checks and the approvals.
        SupportingText(head.result.line, Modifier.weight(1f).padding(horizontal = Spacing.sm), maxLines = QUIET_LINES)
        if (head.onOpen != null) Icon(LocusIcons.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(IconSize.small))
    }
}

private const val QUIET_LINES = 5

/** The font size from which [JoinedButtons] stands one button over the other. */
private const val STACKED_FONT = 1.5f

/**
 * What to do with a result's files: look through them ([review]), or take them back ([undo], null when nothing can be),
 * which asks first. Under the latest result ([filled]) reviewing is the screen's main button; under an earlier one, or
 * while the run goes on, both are quiet. Laid out alike either way, stacked at a large font, so nothing moves when a run ends.
 */
@Composable
internal fun ResultButtons(filled: Boolean, undo: ButtonSpec?, review: ButtonSpec, modifier: Modifier = Modifier) = when {
    !filled && LocalDensity.current.fontScale >= STACKED_FONT -> Column(modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.sm)) {
        // As tall as the main buttons that take their place.
        val tall = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.md)
        listOfNotNull(review, undo).forEach { QuietButton(it, Modifier.fillMaxWidth(), LocusType.mainLabel, tall) }
    }
    !filled -> Row(modifier.fillMaxWidth(), Arrangement.spacedBy(Spacing.sm, Alignment.End), Alignment.CenterVertically) {
        listOfNotNull(undo, review).forEach { QuietButton(it) }
    }
    undo == null -> MainButton(review.label, review.onClick, modifier.fillMaxWidth())
    else -> JoinedButtons(quiet = undo, main = review, modifier)
}

@Composable
private fun QuietButton(spec: ButtonSpec, modifier: Modifier = Modifier, style: TextStyle = LocusType.label, padding: PaddingValues = ButtonDefaults.TextButtonContentPadding) =
    TextButton(onClick = spec.onClick, modifier.heightIn(min = Sizes.mainButton), contentPadding = padding) { Text(spec.label, style = style, textAlign = TextAlign.Center) }
