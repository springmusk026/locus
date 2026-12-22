package dev.locus.feature.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import com.mikepenz.markdown.compose.LocalMarkdownAnnotator
import com.mikepenz.markdown.compose.LocalMarkdownDimens
import com.mikepenz.markdown.compose.components.MarkdownComponentModel
import com.mikepenz.markdown.compose.elements.MarkdownTable
import com.mikepenz.markdown.compose.elements.MarkdownTableHeader
import com.mikepenz.markdown.compose.elements.MarkdownTableRow
import com.mikepenz.markdown.model.MarkdownDimens
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.horizontalScrollEdges
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import kotlin.math.floor
import kotlin.math.max

/**
 * A Markdown table in a reply. One wider than the reply scrolls sideways, as the library's does, but here the scroll
 * is ours so it shows: the columns are sized so the last one in view is cut through its middle, and that edge fades
 * ([horizontalScrollEdges]). A table cut cleanly between two columns read as a table of two columns. In a still
 * picture ([LocalStillPicture]) the table fills the width and its cells wrap instead.
 */
@Composable
internal fun ChatTable(m: MarkdownComponentModel) {
    val columns = remember(m.node) { tableColumns(m.node) }
    val dimens = LocalMarkdownDimens.current
    // Each cell's text says which row and column it is, so a quote of a selection keeps the rows (QuoteText).
    val annotator = LocalMarkdownAnnotator.current
    val cells = remember(annotator) { QuoteText.cellAnnotator(annotator) }
    CompositionLocalProvider(LocalMarkdownAnnotator provides cells) { TableIn(m, columns, dimens) }
}

/** [ChatTable]'s table: fitting the width, scrolling sideways, or wrapping in a still picture. */
@Composable
private fun TableIn(m: MarkdownComponentModel, columns: Int, dimens: MarkdownDimens) {
    BoxWithConstraints {
        if (LocalStillPicture.current) {
            // A picture can't scroll: the columns share the width, and their cells wrap rather than end in "…".
            CompositionLocalProvider(LocalMarkdownDimens provides CellWidth(dimens, maxWidth / max(1, columns), cellPadding = Spacing.sm)) {
                MarkdownTable(
                    m.content, m.node, m.typography.text,
                    headerBlock = { content, header, width, style ->
                        MarkdownTableHeader(content, header, width, style, maxLines = Int.MAX_VALUE, overflow = TextOverflow.Clip)
                    },
                    rowBlock = { content, row, width, style ->
                        MarkdownTableRow(content, row, width, style, maxLines = Int.MAX_VALUE, overflow = TextOverflow.Clip)
                    },
                )
            }
        } else if (dimens.tableCellWidth * columns <= maxWidth) {
            MarkdownTable(m.content, m.node, m.typography.text)
        } else {
            val cell = peekingCellWidth(maxWidth, dimens.tableCellWidth)
            val scroll = rememberScrollState()
            // The table gets its full width here, so it lays out without scrolling itself.
            CompositionLocalProvider(LocalMarkdownDimens provides CellWidth(dimens, cell)) {
                Box(Modifier.horizontalScrollEdges(scroll).horizontalScroll(scroll)) {
                    Box(Modifier.width(cell * columns)) { MarkdownTable(m.content, m.node, m.typography.text) }
                }
            }
        }
    }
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

/** The library's sizes with the table's cells [cellWidth] wide, and [cellPadding] around their text when given. */
private class CellWidth(private val base: MarkdownDimens, private val cellWidth: Dp, private val cellPadding: Dp? = null) : MarkdownDimens by base {
    override val tableCellWidth: Dp get() = cellWidth
    override val tableCellPadding: Dp get() = cellPadding ?: base.tableCellPadding
}

/** How many columns [table] has: its header's cells, as the library counts them. */
internal fun tableColumns(table: ASTNode): Int =
    table.findChildOfType(GFMElementTypes.HEADER)?.children?.count { it.type == GFMTokenTypes.CELL } ?: 0
