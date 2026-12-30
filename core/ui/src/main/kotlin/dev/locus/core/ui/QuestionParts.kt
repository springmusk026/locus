package dev.locus.core.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.R as DesignR
import dev.locus.core.designsystem.ShapedIcon
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.directedBy
import dev.locus.core.designsystem.onContainer
import dev.locus.core.designsystem.verticalScrollEdges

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
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    var all by rememberSaveable(text) { mutableStateOf(false) }
    var cut by remember(text) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    if (collapsed) {
        Text(text, modifier, color = color, style = style.directedBy(text), maxLines = 1, overflow = TextOverflow.Ellipsis)
        return
    }
    Column(modifier) {
        Text(
            text,
            if (all) Modifier.heightIn(max = Sizes.inlineScroll).verticalScrollEdges(scroll).verticalScroll(scroll) else Modifier,
            color = color,
            style = style.directedBy(text),
            overflow = TextOverflow.Ellipsis,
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

/**
 * A question card's top, Locus's and a coding agent's: who [asks] over the [question] itself, which is a heading, large
 * while it's short, and the button that closes the card to one line.
 */
@Composable
fun QuestionHeader(asks: String, question: String, collapsed: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val asked = @Composable {
        QuestionText(
            question, lines = if (question.length <= SHORT_QUESTION) SHORT_LINES else LONG_LINES, collapsed = collapsed,
            modifier = Modifier.semantics { heading() },
            style = when {
                collapsed || question.length > SHORT_QUESTION -> LocusType.rowSupporting
                question.length > TITLE_QUESTION -> LocusType.rowTitleStrong
                else -> LocusType.screenTitle
            },
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (!collapsed && !largeFont()) ShapedIcon(LocusIcons.Chats, Modifier.padding(end = Spacing.lg), Tone.Caution, size = IconSize.hero)
            Column(Modifier.weight(1f)) {
                Text(asks, style = LocusType.label.directedBy(asks), color = Tone.Caution.onContainer())
                if (collapsed) asked()
            }
            QuestionToggle(collapsed, onToggle)
        }
        if (!collapsed) Box(Modifier.padding(top = Spacing.md)) { asked() }
    }
}

/** One sentence reads as a title, two or three as a strong line, a longer question as text. */
private const val TITLE_QUESTION = 70
private const val SHORT_QUESTION = 120
private const val SHORT_LINES = 4
private const val LONG_LINES = 8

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
