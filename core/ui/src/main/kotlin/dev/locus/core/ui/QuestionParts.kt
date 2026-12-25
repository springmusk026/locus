package dev.locus.core.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.verticalScrollEdges
import dev.locus.core.designsystem.R as DesignR

/**
 * What an agent asks, on Locus's question card and a coding agent's: up to [lines] lines with its line breaks, and
 * Show all when that cuts it. Shown whole, it scrolls within [Sizes.inlineScroll], so the answers under it stay in
 * reach. In a [collapsed] card it's one line. TalkBack reads the whole text in every state.
 */
@Composable
fun QuestionText(
    text: String,
    lines: Int,
    collapsed: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = LocusType.rowSupporting,
) {
    var all by rememberSaveable(text) { mutableStateOf(false) }
    var cut by remember(text) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    if (collapsed) {
        SupportingText(text, modifier, style = style, maxLines = 1)
        return
    }
    Column(modifier) {
        SupportingText(
            text,
            if (all) Modifier.heightIn(max = Sizes.inlineScroll).verticalScrollEdges(scroll).verticalScroll(scroll) else Modifier,
            style = style,
            maxLines = if (all) Int.MAX_VALUE else lines,
            // Another width or font size may fit it all: measured again each time it's shown short.
            onTextLayout = { if (!all) cut = it.hasVisualOverflow },
        )
        if (all || cut) {
            TextButton(onClick = { all = !all }, contentPadding = PaddingValues(end = Spacing.sm)) {
                Text(stringResource(if (all) R.string.ui_question_show_less else R.string.ui_approval_arguments_show_all))
            }
        }
    }
}

/** Closes a question card to its title and first line, so the chat above it can be read, and opens it again. */
@Composable
fun QuestionToggle(collapsed: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val state = stringResource(if (collapsed) DesignR.string.common_collapsed else DesignR.string.common_expanded)
    IconButton(onClick = onToggle, modifier = modifier.semantics { stateDescription = state }) {
        Icon(
            LocusIcons.Disclosure,
            contentDescription = stringResource(if (collapsed) R.string.ui_question_expand else R.string.ui_question_collapse),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            // Down while open, up while closed: the way the card moves in the dock.
            modifier = Modifier.rotate(if (collapsed) -QUARTER_TURN else QUARTER_TURN),
        )
    }
}

private const val QUARTER_TURN = 90f
