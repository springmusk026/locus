package dev.locus.core.markdown

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.MultiParagraphIntrinsics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.annotator.AnnotatorSettings
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import com.mikepenz.markdown.compose.LocalMarkdownDimens
import com.mikepenz.markdown.compose.LocalMarkdownInlineContent
import com.mikepenz.markdown.compose.LocalMarkdownPadding
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.elements.LocalTableRowIndex
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownTableBasicText
import com.mikepenz.markdown.model.DefaultMarkdownInlineContent
import com.mikepenz.markdown.model.MarkdownDimens
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.horizontalScrollEdges
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode

/**
 * A Markdown table whose cells show all they hold: text wraps, and a column with a formula, which can't wrap, is at least
 * as wide as the formula (the library's cells are one line that ends in "…", #914). Columns are as wide as what they
 * hold needs ([columnWidths]): short ones take little, long ones share the rest. A table that can't be read in the space
 * scrolls sideways, as the library's does, but here the scroll is ours so it shows: a column is cut at the edge, and that
 * edge fades ([horizontalScrollEdges]).
 *
 * [streaming]: the text is still being written. Columns then move only as [TableNeeds] says, and the table never gets
 * shorter, so what's under it doesn't jump back. [still]: a picture of it, where nothing scrolls, so the columns are
 * squeezed in and a formula that doesn't fit shows its source.
 */
@Composable
fun LocusTable(m: MarkdownComponentModel, modifier: Modifier = Modifier, still: Boolean = false, streaming: Boolean = false) {
    val columns = remember(m.node) { tableColumns(m.node) }
    if (columns == 0) return
    val needs = columnNeeds(m, columns, streaming)
    val density = LocalDensity.current
    val style = m.typography.text
    val sizing = remember(style, density) { TableSizing(textScale(style, density), CellPadding * 2) }
    val height = remember(streaming) { if (streaming) KeptHeight() else null }
    val rows = m.node.children.size
    val gap = LocalMarkdownPadding.current.block
    BoxWithConstraints(if (height == null) modifier else modifier.neverShorter(height, rows, gap), propagateMinConstraints = true) {
        val widths = remember(needs, sizing, maxWidth, still) { columnWidths(maxWidth, needs.map(sizing::need), sizing, scrolls = !still) }
        val total = widths.total()
        if (still || total <= maxWidth + Stroke.hairline) {
            CellTable(m, widths, still)
        } else {
            val scroll = rememberScrollState()
            Box(Modifier.horizontalScrollEdges(scroll).horizontalScroll(scroll), propagateMinConstraints = true) {
                Box(Modifier.width(total), propagateMinConstraints = true) { CellTable(m, widths, still) }
            }
        }
    }
}

/** What the columns of [m]'s table need, without padding. Kept while the text grows, so each cell is measured once. */
@Composable
private fun columnNeeds(m: MarkdownComponentModel, columns: Int, streaming: Boolean): List<ColumnNeed> {
    val style = m.typography.text
    val contents = LocalMarkdownInlineContent.current.inlineContent
    val density = LocalDensity.current
    val fonts = LocalFontFamilyResolver.current
    val settings = annotatorSettings()
    // A streamed text only grows, so its table is the same one while it starts at the same place.
    val table: Any = if (streaming) m.node.startOffset else m.node
    val needs = remember(table, columns, style, contents, density, fonts) { TableNeeds(columns) }
    val growing = streaming && m.content.substring(m.node.endOffset).isBlank()
    return remember(needs, m.node, growing) {
        val cells = CellMeasure(m.content, style, settings, contents, density, fonts)
        needs.read(m.node, growing, cells::size)
    }
}

/** The library's table with our rows: [widths] are the columns' shares of its width. */
@Composable
private fun CellTable(m: MarkdownComponentModel, widths: List<Dp>, still: Boolean) {
    val dimens = LocalMarkdownDimens.current
    CompositionLocalProvider(LocalMarkdownDimens provides remember(dimens) { FillWidth(dimens) }) {
        MarkdownTable(
            m.content, m.node, m.typography.text,
            headerBlock = { content, row, _, style -> TableCells(content, row, widths, style.copy(fontWeight = FontWeight.Bold), rowIndex = 0, still) },
            rowBlock = { content, row, _, style -> TableCells(content, row, widths, style, LocalTableRowIndex.current, still) },
        )
    }
}

/** One row, the header when [rowIndex] is 0. Cells start at the top, so a short one is read beside a long one's first line. */
@Composable
private fun TableCells(content: String, row: ASTNode, widths: List<Dp>, style: TextStyle, rowIndex: Int, still: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        val cells = row.cells()
        widths.forEachIndexed { column, width ->
            // A row that lacks cells, as one being written does, keeps its columns under the header's.
            val cell = cells.getOrNull(column) ?: return@forEachIndexed Spacer(Modifier.weight(width.value))
            Box(
                Modifier.weight(width.value).padding(CellPadding).semantics {
                    if (rowIndex == 0) heading()
                    collectionItemInfo = CollectionItemInfo(rowIndex = rowIndex, rowSpan = 1, columnIndex = column, columnSpan = 1)
                },
            ) {
                val text = @Composable { MarkdownTableBasicText(content, cell, style, maxLines = Int.MAX_VALUE, overflow = TextOverflow.Clip) }
                if (still) FormulasThatFit(width - CellPadding * 2, text) else text()
            }
        }
    }
}

/** [text] with the formulas wider than [room] left as their source, which wraps. */
@Composable
private fun FormulasThatFit(room: Dp, text: @Composable () -> Unit) {
    val contents = LocalMarkdownInlineContent.current.inlineContent
    val density = LocalDensity.current
    val fitting = remember(contents, room, density) { DefaultMarkdownInlineContent(contents.filterValues { it.widthIn(density) <= room }) }
    CompositionLocalProvider(LocalMarkdownInlineContent provides fitting, content = text)
}

/** Measures cells of the table in [content] as they're drawn, without laying them out. */
private class CellMeasure(
    private val content: String,
    private val style: TextStyle,
    private val settings: AnnotatorSettings,
    private val contents: Map<String, InlineTextContent>,
    private val density: Density,
    private val fonts: FontFamily.Resolver,
) {
    private val scale = textScale(style, density)

    /** [cell]'s width, or [soFar], its column's, when it's plainly not wider. */
    fun size(cell: ASTNode, header: Boolean, soFar: CellSize): CellSize {
        val source = cell.getTextInNode(content)
        // A formula stands in the source as one character ([placeholderFor]), whatever its width.
        val maths = source.filter { it.code >= PLACEHOLDER_BASE }
        if (maths.isEmpty() && atMost(source.length) <= soFar.line && atMost(longestRun(source)) <= soFar.word) return soFar
        val formulas = maths.mapNotNull { contents[inlineTag(it.code - PLACEHOLDER_BASE)]?.widthIn(density) }
        val cellStyle = if (header) style.copy(fontWeight = FontWeight.Bold) else style
        val text = buildAnnotatedString {
            pushStyle(cellStyle.toSpanStyle())
            buildMarkdownAnnotatedString(content, cell, settings)
            pop()
        }
        // Formulas are measured by their own width; their source, which the text holds in their place, isn't shown.
        val shown = buildAnnotatedString {
            var from = 0
            text.getStringAnnotations(INLINE_CONTENT, 0, text.length).filter { it.item in contents }.sortedBy { it.start }.forEach {
                append(text.subSequence(from, maxOf(from, it.start)))
                from = it.end
            }
            append(text.subSequence(from, text.length))
        }
        val measured = MultiParagraphIntrinsics(shown, cellStyle, emptyList(), density, fonts)
        return with(density) {
            // A hairline more, so rounding never wraps what fits.
            val line = measured.maxIntrinsicWidth.toDp() + Stroke.hairline
            val word = minOf(measured.minIntrinsicWidth.toDp() + Stroke.hairline, LongestWord * scale)
            CellSize(line + formulas.total(), maxOf(word, formulas.maxOrNull() ?: 0.dp))
        }
    }

    /** A width [characters] can't pass: each as wide as the widest are. */
    private fun atMost(characters: Int): Dp = with(density) { (style.fontSize.toPx() * WIDEST_CHAR * characters).toDp() }

    private fun longestRun(source: CharSequence): Int = source.split(' ').maxOf { it.length }
}

/** This formula's width, with a little more so rounding never leaves it without room. */
private fun InlineTextContent.widthIn(density: Density): Dp = with(density) { placeholder.width.toDp() } + Stroke.hairline

/** [style]'s size over the default one, up to a point: beyond it a column is a few characters less rather than wider still. */
private fun textScale(style: TextStyle, density: Density): Float =
    (with(density) { style.fontSize.toDp() } / DefaultText).coerceIn(1f, MAX_TEXT_SCALE)

/** The most a table has been tall, at [width], when it had [rows]. */
private class KeptHeight(var width: Int = -1, var height: Int = 0, var rows: Int = 0)

/**
 * Keeps the height the content had: columns that change width can make a table's rows shorter, and all under it would
 * move back. The next rows fill the room. A new width (a turned phone) starts over. Before a line is one of the [rows]
 * the renderer takes it for a block of its own and puts its [gap] above it; where the row then only fills room already
 * kept, that gap goes with nothing in its place, so it's kept too.
 */
private fun Modifier.neverShorter(kept: KeptHeight, rows: Int, gap: Dp): Modifier = layout { measurable, constraints ->
    if (kept.width != constraints.maxWidth) {
        kept.width = constraints.maxWidth
        kept.height = 0
    } else if (rows > kept.rows) {
        kept.height += gap.roundToPx()
    }
    kept.rows = rows
    val placeable = measurable.measure(constraints.copy(minHeight = kept.height.coerceIn(constraints.minHeight, constraints.maxHeight)))
    kept.height = maxOf(kept.height, placeable.height)
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/** The library's sizes with no width per cell, so its table fills the width it's given and never scrolls itself. */
private class FillWidth(base: MarkdownDimens) : MarkdownDimens by base {
    override val tableCellWidth: Dp get() = 0.dp
}

private val CellPadding = Spacing.sm
private val DefaultText = 16.dp // design-exception: the body text size other sizes are compared with

/** The longest word a column widens for; a longer one (a path, a link) breaks. */
private val LongestWord = 144.dp // design-exception: a width of text, about 18 letters

/** How far a column widens with the text size. */
private const val MAX_TEXT_SCALE = 1.6f

/** In ems; an emoji is the widest, at about 1.25 for its two characters. */
private const val WIDEST_CHAR = 1.25f

/** How Compose marks inline content in a text (`appendInlineContent`). */
private const val INLINE_CONTENT = "androidx.compose.foundation.text.inlineContent"
