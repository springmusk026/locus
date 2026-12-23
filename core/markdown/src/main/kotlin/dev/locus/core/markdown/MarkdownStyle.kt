package dev.locus.core.markdown

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.DefaultMarkdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import dev.locus.core.designsystem.LocusType

/**
 * The one type scale for rendered Markdown, from the design system's roles: a document's headings
 * step down from a screen title to a label, and its prose is [LocusType.body] (or [body], for a
 * card that wants smaller text). Chat messages and Workspace's Markdown previews share it, so a
 * heading is the same size wherever it's read.
 *
 * [compact] is for Markdown inside a card (a helper's answer, a note), where `#` can't be bigger than
 * the card's own title: every heading is a card title or a label.
 */
@Composable
fun documentTypography(body: TextStyle = LocusType.body, compact: Boolean = false): MarkdownTypography = markdownTypography(
    h1 = if (compact) LocusType.cardTitle else LocusType.screenTitle,
    h2 = if (compact) LocusType.cardTitle else LocusType.stateTitle,
    h3 = if (compact) LocusType.label else LocusType.cardTitle,
    h4 = if (compact) LocusType.label else LocusType.cardTitle,
    h5 = LocusType.label,
    h6 = LocusType.label,
    text = body,
    paragraph = body,
    code = LocusType.code,
    inlineCode = LocusType.code,
)

/**
 * This type scale for text that may hold [math]: a line with a formula taller than the line height grows to hold it, where
 * the fixed line height let it run into the lines above and below (#896). Other lines, and text without formulas, stay as
 * they are.
 */
@Composable
fun MarkdownTypography.withRoomFor(math: MathText): MarkdownTypography {
    if (!math.typeset) return this
    return remember(this) {
        DefaultMarkdownTypography(
            h1 = h1.growing(), h2 = h2.growing(), h3 = h3.growing(), h4 = h4.growing(), h5 = h5.growing(), h6 = h6.growing(),
            text = text.growing(), paragraph = paragraph.growing(), quote = quote.growing(), table = table.growing(), alertTitle = alertTitle.growing(),
            ordered = ordered.growing(), bullet = bullet.growing(), list = list.growing(),
            code = code, inlineCode = inlineCode, textLink = textLink,
        )
    }
}

/** This style with its line height as the least a line takes. */
private fun TextStyle.growing(): TextStyle = copy(lineHeightStyle = (lineHeightStyle ?: LineHeightStyle(LineHeightStyle.Alignment.Proportional, LineHeightStyle.Trim.None)).copy(mode = LineHeightStyle.Mode.PerLine))
