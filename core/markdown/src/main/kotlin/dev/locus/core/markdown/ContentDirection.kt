package dev.locus.core.markdown

import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import com.mikepenz.markdown.compose.LocalMarkdownPadding
import com.mikepenz.markdown.compose.LocalMarkdownTypography
import com.mikepenz.markdown.compose.components.MarkdownComponent
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.components.MarkdownComponents
import com.mikepenz.markdown.compose.components.markdownComponents
import com.mikepenz.markdown.model.MarkdownAnnotator
import com.mikepenz.markdown.model.MarkdownPadding
import com.mikepenz.markdown.model.MarkdownTypography
import com.mikepenz.markdown.model.markdownAnnotator
import dev.locus.core.designsystem.contentDirection
import dev.locus.core.designsystem.hasRightToLeftWords
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMTokenTypes

/*
 * Markdown in the direction of its own text (#974, docs/design/localization.md, "Right to left and digits"): each
 * paragraph and heading by its first letter ([byContent]); a list, a quote or a table as one block, its markers, bar and
 * columns on the side its text starts ([directed]); code and addresses left to right inside it ([isolatingCode]).
 */

/** These styles with every one for prose reading by its content, and code left to right. */
fun MarkdownTypography.byContent(): MarkdownTypography = DirectedTypography(this, align = null)

/** [base]'s styles by content; inside a block, [align] keeps every line on the block's side, whatever language it is in. */
private data class DirectedTypography(val base: MarkdownTypography, val align: TextAlign?) : MarkdownTypography by base {
    override val text = base.text.prose()
    override val code = base.code.copy(textDirection = TextDirection.Ltr)
    override val h1 = base.h1.prose()
    override val h2 = base.h2.prose()
    override val h3 = base.h3.prose()
    override val h4 = base.h4.prose()
    override val h5 = base.h5.prose()
    override val h6 = base.h6.prose()
    override val quote = base.quote.prose()
    override val paragraph = base.paragraph.prose()
    override val list = base.list.prose()
    override val table = base.table.prose()
    override val alertTitle = base.alertTitle.prose()

    private fun TextStyle.prose() = copy(textDirection = TextDirection.Content, textAlign = align ?: textAlign)
}

/** [base] with lists, quotes, alerts and tables laid out in the direction their text reads. */
fun directed(base: MarkdownComponents = markdownComponents()): MarkdownComponents = object : MarkdownComponents by base {
    override val paragraph: MarkdownComponent = { m -> Prose(m) { base.paragraph(m) } }
    override val heading1: MarkdownComponent = { m -> Prose(m) { base.heading1(m) } }
    override val heading2: MarkdownComponent = { m -> Prose(m) { base.heading2(m) } }
    override val heading3: MarkdownComponent = { m -> Prose(m) { base.heading3(m) } }
    override val heading4: MarkdownComponent = { m -> Prose(m) { base.heading4(m) } }
    override val heading5: MarkdownComponent = { m -> Prose(m) { base.heading5(m) } }
    override val heading6: MarkdownComponent = { m -> Prose(m) { base.heading6(m) } }
    override val setextHeading1: MarkdownComponent = { m -> Prose(m) { base.setextHeading1(m) } }
    override val setextHeading2: MarkdownComponent = { m -> Prose(m) { base.setextHeading2(m) } }
    override val orderedList: MarkdownComponent = { m -> DirectedBlock(m) { if (hasFormulas()) NumbersOnBaseline(it) else base.orderedList(it) } }
    override val unorderedList: MarkdownComponent = { m -> DirectedBlock(m) { if (hasFormulas()) BulletsOnBaseline(it) else base.unorderedList(it) } }
    override val blockQuote: MarkdownComponent = { m -> DirectedBlock(m) { model -> FullWidth { BarAtStart { base.blockQuote(model) } } } }
    override val alert: MarkdownComponent = { m -> DirectedBlock(m) { model -> FullWidth { BarAtStart { base.alert(model) } } } }
    override val table: MarkdownComponent = { m -> DirectedBlock(m) { base.table(it) } }
}

/**
 * A paragraph or heading. The renderer makes it as wide as its words, which would leave a short Arabic one at the left of
 * an English page; one in the page's own direction stays as it is.
 */
@Composable
private fun Prose(m: MarkdownComponentModel, content: @Composable () -> Unit) {
    val page = LocalLayoutDirection.current
    val own = remember(m.content, m.node) { contentDirection(m.node.getTextInNode(m.content)) }
    Box(if (own == null || own == page) Modifier else Modifier.fillMaxWidth(), propagateMinConstraints = true) { content() }
}

/** [content] as wide as the page, so that its start is the page's edge on the side it reads from. */
@Composable
private fun FullWidth(content: @Composable () -> Unit) = Box(Modifier.fillMaxWidth(), propagateMinConstraints = true) { content() }

/**
 * [content] in the direction [m]'s text reads. What is nested in it (a list in a list, a quote in a list) keeps the
 * outer block's, so markers don't jump from side to side.
 */
@Composable
private fun DirectedBlock(m: MarkdownComponentModel, content: @Composable (MarkdownComponentModel) -> Unit) {
    val outer = LocalLayoutDirection.current
    val nested = (LocalMarkdownTypography.current as? DirectedTypography)?.align != null
    val direction = remember(m.content, m.node, outer) { blockDirection(m.node.getTextInNode(m.content)) ?: outer }
    val rtl = direction == LayoutDirection.Rtl
    // The usual case, all of it left to right in a left-to-right app, stays as the renderer lays it out.
    val allLeftToRight = !rtl && outer == LayoutDirection.Ltr && !hasRightToLeftWords(m.node.getTextInNode(m.content))
    val asIs = nested || allLeftToRight
    val align = if (rtl) TextAlign.Right else TextAlign.Left
    val base = LocalMarkdownTypography.current
    val typography = remember(base, align, asIs) { if (asIs) base else DirectedTypography(base, align) }
    CompositionLocalProvider(LocalLayoutDirection provides if (asIs) outer else direction, LocalMarkdownTypography provides typography) {
        content(if (asIs) m else m.copy(typography = typography))
    }
}

/** The first letter's direction outside code and addresses, which say nothing about the language around them. */
internal fun blockDirection(source: CharSequence): LayoutDirection? =
    contentDirection(source.replace(NOT_PROSE, " ")) ?: contentDirection(source)

private val NOT_PROSE = Regex("""`[^`\n]*`|\]\([^)\n]*\)|https?://\S+""")

/** The renderer draws a quote's bar at the left whatever the layout; right to left, its distance is measured from the right. */
@Composable
private fun BarAtStart(content: @Composable () -> Unit) {
    if (LocalLayoutDirection.current == LayoutDirection.Ltr) return content()
    val padding = LocalMarkdownPadding.current.let { (it as? BarPadding)?.base ?: it }
    BoxWithConstraints(propagateMinConstraints = true) {
        val width = maxWidth
        val mirrored = remember(padding, width) { BarPadding(padding, width) }
        CompositionLocalProvider(LocalMarkdownPadding provides mirrored, content = content)
    }
}

private class BarPadding(val base: MarkdownPadding, width: Dp) : MarkdownPadding by base {
    override val blockQuoteBar: PaddingValues.Absolute = base.blockQuoteBar.let { bar ->
        PaddingValues.Absolute(
            left = width - bar.calculateLeftPadding(LayoutDirection.Ltr),
            top = bar.calculateTopPadding(),
            bottom = bar.calculateBottomPadding(),
        )
    }
}

/**
 * [base], with inline code and bare addresses kept apart from the right-to-left text around them (Unicode isolates), so
 * `./gradlew test --info` and `/etc/` keep their order in an Arabic sentence. The marks go in only when the text has
 * right-to-left letters, stay outside the code itself, and are left out of quotes.
 */
fun isolatingCode(base: MarkdownAnnotator = markdownAnnotator()): MarkdownAnnotator {
    // Asked for every piece of a text, so the last text's answer is kept.
    var checked: String? = null
    var rtl = false
    return markdownAnnotator(base.config) { content, child ->
        if (checked !== content) {
            checked = content
            rtl = hasRightToLeftWords(content)
        }
        if (rtl) {
            // One mark too many does nothing, so a code span at the end of bold text closes there and after it.
            if (child.previous()?.endsLeftToRight() == true) append(END_ISOLATE)
            if (child.type in LTR_SPANS) append(LTR_ISOLATE)
        }
        base.annotate?.invoke(this, content, child) ?: false
    }
}

private fun ASTNode.previous(): ASTNode? = parent?.children?.let { siblings -> siblings.getOrNull(siblings.indexOf(this) - 1) }

/** Whether the last thing in this node, past closing marks as `**`, is code or an address. */
private fun ASTNode.endsLeftToRight(): Boolean =
    type in LTR_SPANS || children.lastOrNull { it.type != MarkdownTokenTypes.EMPH && it.type != GFMTokenTypes.TILDE }?.endsLeftToRight() == true

private val LTR_SPANS = setOf(MarkdownElementTypes.CODE_SPAN, MarkdownElementTypes.AUTOLINK, MarkdownTokenTypes.AUTOLINK, GFMTokenTypes.GFM_AUTOLINK)

private const val LTR_ISOLATE = '\u2066'
private const val END_ISOLATE = '\u2069'
