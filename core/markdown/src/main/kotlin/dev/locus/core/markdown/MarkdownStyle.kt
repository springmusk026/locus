package dev.locus.core.markdown

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import com.mikepenz.markdown.compose.LocalMarkdownInlineContent
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.elements.MarkdownBulletList
import com.mikepenz.markdown.compose.elements.MarkdownOrderedList
import com.mikepenz.markdown.compose.elements.listDepth
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.MarkdownTypography
import dev.locus.core.designsystem.LocusType

/**
 * The one type scale for rendered Markdown, from the design system's roles: a document's headings
 * step down from a screen title to a label, and its prose is [LocusType.body] (or [body], for a
 * card that wants smaller text). Chat messages and Workspace's Markdown previews share it, so a
 * heading is the same size wherever it's read.
 *
 * Each paragraph and heading reads in the direction of its own text ([byContent]).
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
).byContent()

/**
 * This type scale for a text with [math]: a line with a formula taller than the line height grows to hold it, where the
 * fixed line height let it run into the lines above and below (#896). Other lines, and text without typeset formulas,
 * stay as they are.
 */
fun MarkdownTypography.withRoomFor(math: MathText): MarkdownTypography =
    if (math.inlineContent.inlineContent.isEmpty()) this else RoomyTypography(this)

/** Whether the text being rendered has typeset formulas. */
@Composable
internal fun hasFormulas(): Boolean = LocalMarkdownInlineContent.current.inlineContent.isNotEmpty()

/** The library's list with each marker on the baseline of its item's first line, which a tall formula moves down. */
@Composable
internal fun BulletsOnBaseline(m: MarkdownComponentModel) =
    MarkdownBulletList(m.content, m.node, m.typography.bullet, m.listDepth, markerModifier = OnBaseline, listModifier = OnBaseline)

/** [BulletsOnBaseline] for a numbered list. */
@Composable
internal fun NumbersOnBaseline(m: MarkdownComponentModel) =
    MarkdownOrderedList(m.content, m.node, m.typography.ordered, m.listDepth, markerModifier = OnBaseline, listModifier = OnBaseline)

private val OnBaseline: RowScope.() -> Modifier = { Modifier.alignByBaseline() }

/** [base] with each line height as the least a line takes, for every style a formula can stand in. */
private data class RoomyTypography(val base: MarkdownTypography) : MarkdownTypography by base {
    override val text = base.text.growing()
    override val h1 = base.h1.growing()
    override val h2 = base.h2.growing()
    override val h3 = base.h3.growing()
    override val h4 = base.h4.growing()
    override val h5 = base.h5.growing()
    override val h6 = base.h6.growing()
    override val quote = base.quote.growing()
    override val paragraph = base.paragraph.growing()
    override val list = base.list.growing()
    override val table = base.table.growing()
    override val alertTitle = base.alertTitle.growing()

    private fun TextStyle.growing() = copy(lineHeightStyle = (lineHeightStyle ?: LineHeightStyle.Default).copy(mode = LineHeightStyle.Mode.PerLine))
}
