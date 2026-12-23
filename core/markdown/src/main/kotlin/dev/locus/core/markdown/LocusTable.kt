package dev.locus.core.markdown

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.compose.LocalMarkdownDimens
import com.mikepenz.markdown.compose.LocalMarkdownInlineContent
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
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import kotlin.math.floor
import kotlin.math.max

/**
 * A Markdown table whose cells show all they hold: text wraps, and a column with a formula, which can't wrap, is at least
 * as wide as the formula (the library's cells are one line that ends in "…", #914). One wider than the space scrolls
 * sideways, as the library's does, but here the scroll is ours so it shows: the columns are sized so the last one in view
 * is cut through its middle, and that edge fades ([horizontalScrollEdges]). A table cut cleanly between two columns read
 * as a table of two columns. [still]: a picture of it, where nothing scrolls, so the columns share the width and a
 * formula that doesn't fit shows its source.
 */
@Composable
fun LocusTable(m: MarkdownComponentModel, modifier: Modifier = Modifier, still: Boolean = false) {
    val dimens = LocalMarkdownDimens.current
    val columns = remember(m.node) { tableColumns(m.node) }
    if (columns == 0) return
    val contents = LocalMarkdownInlineContent.current.inlineContent
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        if (still) {
            val cell = maxWidth / columns
            val room = cell - Spacing.sm * 2
            val fitting = remember(contents, room, density) { DefaultMarkdownInlineContent(contents.filterValues { it.widthIn(density) <= room }) }
            CompositionLocalProvider(LocalMarkdownInlineContent provides fitting) {
                CellTable(m, List(columns) { cell }, CellWidth(dimens, cell, cellPadding = Spacing.sm))
            }
            return@BoxWithConstraints
        }
        val formulas = remember(m.node, m.content, contents, density) { formulaWidths(m.content, m.node, columns, contents, density) }
        val widths = remember(formulas, maxWidth, dimens, density) {
            val around = dimens.tableCellPadding * 2
            // Larger text gets a wider column, up to a point, or its words break in the middle.
            val cell = around + (dimens.tableCellWidth - around) * density.fontScale.coerceIn(1f, MAX_TEXT_SCALE)
            columnWidths(maxWidth, cell, formulas.map { if (it > 0.dp) it + around else 0.dp })
        }
        val total = widths.total()
        val sized = CellWidth(dimens, total / columns)
        if (total <= maxWidth) {
            CellTable(m, widths, sized)
        } else {
            val scroll = rememberScrollState()
            // The table gets its full width here, so it lays out without scrolling itself.
            Box(Modifier.horizontalScrollEdges(scroll).horizontalScroll(scroll)) {
                Box(Modifier.width(total)) { CellTable(m, widths, sized) }
            }
        }
    }
}

/** The library's table with our rows: [widths] are the columns' shares of its width. */
@Composable
private fun CellTable(m: MarkdownComponentModel, widths: List<Dp>, dimens: MarkdownDimens) {
    CompositionLocalProvider(LocalMarkdownDimens provides dimens) {
        MarkdownTable(
            m.content, m.node, m.typography.text,
            headerBlock = { content, row, _, style -> TableCells(content, row, widths, style.copy(fontWeight = FontWeight.Bold), rowIndex = 0) },
            rowBlock = { content, row, _, style -> TableCells(content, row, widths, style, LocalTableRowIndex.current) },
        )
    }
}

/** One row, the header when [rowIndex] is 0. */
@Composable
private fun TableCells(content: String, row: ASTNode, widths: List<Dp>, style: TextStyle, rowIndex: Int) {
    val padding = LocalMarkdownDimens.current.tableCellPadding
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        row.cells().take(widths.size).forEachIndexed { column, cell ->
            Box(
                Modifier.padding(padding).weight(widths[column].value).semantics {
                    if (rowIndex == 0) heading()
                    collectionItemInfo = CollectionItemInfo(rowIndex = rowIndex, rowSpan = 1, columnIndex = column, columnSpan = 1)
                },
            ) {
                MarkdownTableBasicText(content, cell, style, maxLines = Int.MAX_VALUE, overflow = TextOverflow.Clip)
            }
        }
    }
}

/** The width of the widest formula in each column of [table]; 0 for a column without one. */
private fun formulaWidths(content: String, table: ASTNode, columns: Int, contents: Map<String, InlineTextContent>, density: Density): List<Dp> {
    val widths = MutableList(columns) { 0.dp }
    if (contents.isEmpty()) return widths
    table.children.filter { it.type == GFMElementTypes.HEADER || it.type == GFMElementTypes.ROW }.forEach { row ->
        row.cells().take(columns).forEachIndexed { column, cell ->
            cell.getTextInNode(content).forEach { c ->
                contents[inlineTag(c.code - PLACEHOLDER_BASE)]?.let { widths[column] = maxOf(widths[column], it.widthIn(density)) }
            }
        }
    }
    return widths
}

/** This formula's width, with a little more so rounding never leaves it without room. */
private fun InlineTextContent.widthIn(density: Density): Dp = with(density) { placeholder.width.toDp() } + Stroke.hairline

/**
 * The columns' widths: [cell], or what a column [needs] when that's more. When they don't all fit [viewport], [cell] moves
 * a little, if it can, so that a column is cut at the edge and shows there is more.
 */
internal fun columnWidths(viewport: Dp, cell: Dp, needs: List<Dp>): List<Dp> {
    fun widths(cell: Dp) = needs.map { maxOf(it, cell) }
    val plain = widths(cell)
    return when {
        plain.total() <= viewport -> plain
        needs.none { it > cell } -> widths(peekingCellWidth(viewport, cell))
        else -> CELL_SCALES.asSequence().map { widths(cell * it) }.firstOrNull { cutPart(viewport, it) in PEEK_MIN..PEEK_MAX } ?: plain
    }
}

private fun List<Dp>.total(): Dp = fold(0.dp, Dp::plus)

/** How much of the column at [viewport]'s edge is in view, from 0 to 1. */
private fun cutPart(viewport: Dp, widths: List<Dp>): Float {
    var left = viewport
    for (width in widths) {
        if (width > left) return left / width
        left -= width
    }
    return 1f
}

/**
 * A column width near [cell] that leaves part of a column showing at [viewport]'s edge: kept when the edge already
 * falls inside a column, else narrowed so it falls through the middle of one.
 */
internal fun peekingCellWidth(viewport: Dp, cell: Dp): Dp {
    val fits = viewport / cell
    val part = fits - floor(fits)
    if (part in PEEK_MIN..PEEK_MAX) return cell
    return viewport / (max(1f, floor(fits)) + PEEK_HALF)
}

private const val PEEK_MIN = 0.3f
private const val PEEK_MAX = 0.7f
private const val PEEK_HALF = 0.5f

/** What a column's width may be scaled by to show a cut column: narrower first, which shows more of the table. */
private val CELL_SCALES = (0..15).map { 1f - it * 0.02f } + (1..15).map { 1f + it * 0.02f }

/** How far a column widens with the font size. */
private const val MAX_TEXT_SCALE = 1.6f

/** The library's sizes with the table's cells [cellWidth] wide on average, and [cellPadding] around their text when given. */
private class CellWidth(private val base: MarkdownDimens, private val cellWidth: Dp, private val cellPadding: Dp? = null) : MarkdownDimens by base {
    override val tableCellWidth: Dp get() = cellWidth
    override val tableCellPadding: Dp get() = cellPadding ?: base.tableCellPadding
}

private fun ASTNode.cells(): List<ASTNode> = children.filter { it.type == GFMTokenTypes.CELL }

/** How many columns [table] has: its header's cells, as the library counts them. */
internal fun tableColumns(table: ASTNode): Int = table.findChildOfType(GFMElementTypes.HEADER)?.cells()?.size ?: 0
