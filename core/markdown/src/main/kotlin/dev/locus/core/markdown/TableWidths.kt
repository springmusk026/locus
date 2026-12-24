package dev.locus.core.markdown

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/** How wide some text is: [line] all on one line, [word] its longest part that doesn't wrap (a word, a formula). */
internal data class CellSize(val line: Dp, val word: Dp) {
    fun with(other: CellSize) = CellSize(maxOf(line, other.line), maxOf(word, other.word))
}

/** How far a column's first cell under its header is: not begun, being written, or finished. */
internal enum class FirstCell { AHEAD, WRITING, DONE }

/**
 * What a column's cells need, by its header alone until its [cell] is [FirstCell.DONE]. [first]: what its header
 * and first cell alone need, as far as it's written, which say whether the table scrolls and how long columns share the
 * room ([columnWidths]).
 */
internal data class ColumnNeed(val size: CellSize, val cell: FirstCell = FirstCell.DONE, val first: CellSize = size) {
    val known: Boolean get() = cell == FirstCell.DONE
}

/**
 * What each column of one table needs, read once per cell however often [read] is called: only cells that came since are
 * measured. While the table is being written ([read]'s `growing`) a cell counts once it's finished, when the `|` after
 * it has come, and after the first row only one longer than all above it moves a column. The first row's cell being
 * written is measured as it grows, so its column can get its share of the room before it's finished.
 */
internal class TableNeeds(private val columns: Int) {
    private var sizes = List(columns) { CellSize(0.dp, 0.dp) }
    private var firstSizes: List<CellSize>? = null

    /** The next cell to read: its row (0 is the header) and its place in the row. */
    private var row = 0
    private var column = 0

    fun read(table: ASTNode, growing: Boolean, measure: (cell: ASTNode, header: Boolean, soFar: CellSize) -> CellSize): List<ColumnNeed> {
        val rows = table.children.filter { it.type == GFMElementTypes.HEADER || it.type == GFMElementTypes.ROW }
        // The header is whole once there is a table; the last row under it may still be growing.
        val whole = if (growing) maxOf(1, rows.size - 1) else rows.size
        while (row < whole) {
            readCells(rows[row].cells(), measure)
            if (row == 1) firstSizes = sizes
            row++
            column = 0
        }
        if (row < rows.size) readCells(rows[row].closedCells(), measure)
        return needs(rows, growing, measure)
    }

    private fun needs(rows: List<ASTNode>, growing: Boolean, measure: (ASTNode, Boolean, CellSize) -> CellSize): List<ColumnNeed> {
        // The first row's cell being written, while there is one.
        val writing = if (growing && row == 1) rows.getOrNull(1)?.cells()?.getOrNull(column) else null
        return sizes.mapIndexed { i, size ->
            when {
                !growing || row > 1 || i < column -> ColumnNeed(size, FirstCell.DONE, firstSizes?.get(i) ?: size)
                writing != null && i == column -> ColumnNeed(size, FirstCell.WRITING, measure(writing, false, size))
                else -> ColumnNeed(size, FirstCell.AHEAD)
            }
        }
    }

    private fun readCells(cells: List<ASTNode>, measure: (ASTNode, Boolean, CellSize) -> CellSize) {
        val until = minOf(cells.size, columns)
        if (column >= until) return
        sizes = sizes.mapIndexed { i, soFar -> if (i in column until until) soFar.with(measure(cells[i], row == 0, soFar)) else soFar }
        column = until
    }

    /** The cells of a row being written that a `|` has ended. */
    private fun ASTNode.closedCells(): List<ASTNode> {
        val lastBar = children.indexOfLast { it.type == GFMTokenTypes.TABLE_SEPARATOR }
        return children.take(lastBar + 1).filter { it.type == GFMTokenTypes.CELL }
    }
}

/** The widths a table's text asks for, at its text size: [scale] is that size over the default. [padding]: a cell's, both sides. */
internal class TableSizing(scale: Float, private val padding: Dp) {
    /** The least a column of long text gets: about nine characters a line. */
    val readable = READABLE * scale

    private val step = STEP * scale
    private val widest = WIDEST * scale

    fun need(need: ColumnNeed): ColumnNeed = need.copy(size = need.size.padded(), first = need.first.padded())

    private fun CellSize.padded() = CellSize(maxOf(steps(line), word) + padding, word + padding)

    /** Rounded up, so a cell a letter longer than those before it seldom moves the columns. */
    private fun steps(width: Dp): Dp = step * ceil(width / step)

    /** The least a column holding [size] can be and still read well; one not [known] yet may hold long text. */
    fun least(size: CellSize, known: Boolean): Dp = atLeast(size, known, readable)

    /**
     * The least [need]'s column gets in a table that fits: a short one all it needs, a long one less than [least], so the
     * longest gets the room. Short or long by its first cell, so a longer one further down never narrows it.
     */
    fun narrowest(need: ColumnNeed): Dp {
        val short = need.known && need.first.line <= readable + padding
        return atLeast(need.size, known = true, if (short) readable else readable * NARROWEST)
    }

    private fun atLeast(size: CellSize, known: Boolean, text: Dp) = (if (known) minOf(size.line, text + padding) else text + padding).coerceAtLeast(size.word)

    /**
     * How much of the room a column of long text gets beside others: the root of its length, which evens out their
     * heights. By its first cell, as rows are much alike: a longer one further down then doesn't widen its column and
     * make every row above it shorter, which moves back all that's under them. In doublings, so a cell being written
     * widens its column a few times at most, and finishing it changes nothing. Until its text passes a line, a column
     * that isn't finished gets next to nothing beyond what its header needs, or it would give the room back later.
     */
    fun weight(need: ColumnNeed): Float {
        val lines = (need.first.line - padding) / readable
        if (!need.known && (need.cell == FirstCell.AHEAD || lines <= 1f)) return NEXT_TO_NOTHING
        return sqrt(2f.pow(floor(log2(lines.coerceIn(1f, MAX_LINES)))))
    }

    /** What a column gets in a table that scrolls: a few lines of its text rather than many. */
    fun comfortable(need: ColumnNeed, viewport: Dp): Dp {
        val wanted = (readable * maxOf(weight(need), 1f)).coerceIn(readable * COMFORT, widest) + padding
        return minOf(wanted, viewport * MOST_OF_VIEW, if (need.known) need.size.line else wanted).coerceAtLeast(need.size.word)
    }

    private companion object {
        val READABLE = 72.dp // design-exception: a width of text, about nine letters
        val STEP = 8.dp // design-exception: a width of text, about one letter
        val WIDEST = 240.dp // design-exception: a width of text, about 30 letters
        const val COMFORT = 1.5f
        const val NARROWEST = 0.75f
        const val MAX_LINES = 16f
        const val NEXT_TO_NOTHING = 0.001f

        /** No column of text fills the view on its own, or nothing would say there's another. */
        const val MOST_OF_VIEW = 0.8f
    }
}

/**
 * The columns' widths in [viewport], from what each [needs] ([TableSizing.need]):
 *
 * 1. Every cell fits on one line: each column takes what it needs, the last one the rest.
 * 2. Else short columns keep what they need and the long ones share the rest, if the first row leaves each enough to
 *    read well ([TableSizing.least]) and no word breaks. Later rows don't turn a table that fits into one that scrolls unless they
 *    hold a word too long, so a table being written doesn't change its kind under the reader.
 * 3. Else the table is wider than [viewport] and scrolls, with a column cut at the edge to show it. When it can't
 *    ([scrolls] false: a picture), the columns are squeezed in, down to their longest word and then below it.
 */
internal fun columnWidths(viewport: Dp, needs: List<ColumnNeed>, sizing: TableSizing, scrolls: Boolean = true): List<Dp> {
    val most = needs.map { if (it.known) it.size.line else maxOf(viewport, it.size.word) }
    val words = needs.map { it.size.word }
    val weights = needs.map(sizing::weight)
    val fits = words.total() <= viewport && (!scrolls || needs.map { sizing.least(it.first, it.known) }.total() <= viewport)
    return when {
        most.total() <= viewport -> most.dropLast(1) + (viewport - most.dropLast(1).total())
        fits -> share(viewport, needs.map { sizing.narrowest(it) }.toward(words, viewport), most, weights)
        scrolls -> cutAtEdge(viewport, needs.map { sizing.comfortable(it, viewport) }, needs.map { sizing.least(it.size, it.known) })
        // The widest words break first, so short ones stay whole.
        else -> share(viewport, words.map { 0.dp }, words, words.map { 1f })
    }
}

/** These widths, or if they don't fit [room], as far toward the narrower [words] as it takes, all in step. */
private fun List<Dp>.toward(words: List<Dp>, room: Dp): List<Dp> {
    if (total() <= room) return this
    val part = (room - words.total()) / (total() - words.total())
    return zip(words) { width, word -> word + (width - word) * part }
}

/** [room] shared by [weights], each column kept from its [least] to its [most]; their totals lie on either side of [room]. */
private fun share(room: Dp, least: List<Dp>, most: List<Dp>, weights: List<Float>): List<Dp> {
    fun at(unit: Dp) = weights.indices.map { (unit * weights[it]).coerceIn(least[it], most[it]) }
    var low = 0.dp
    var high = most.maxOf { it } / weights.min()
    repeat(SHARE_STEPS) {
        val middle = (low + high) / 2
        if (at(middle).total() > room) high = middle else low = middle
    }
    return at(low)
}

/**
 * [widths] moved a little, if that's what it takes, so [viewport]'s edge falls inside a column rather than between two:
 * the columns with room to give (wider than [least]) first, else all of them wider.
 */
private fun cutAtEdge(viewport: Dp, widths: List<Dp>, least: List<Dp>): List<Dp> {
    val moved = SCALES.asSequence().map { by -> widths.mapIndexed { i, w -> if (w > least[i]) maxOf(w * by, least[i]) else w } }
    val wider = SCALES.asSequence().filter { it > 1f }.map { by -> widths.map { it * by } }
    return (moved + wider).firstOrNull { it.total() > viewport && cutPart(viewport, it) in PEEK_MIN..PEEK_MAX } ?: widths
}

/** How much of the column at [viewport]'s edge is in view, from 0 to 1. */
internal fun cutPart(viewport: Dp, widths: List<Dp>): Float {
    var left = viewport
    for (width in widths) {
        if (width > left) return left / width
        left -= width
    }
    return 1f
}

internal fun List<Dp>.total(): Dp = fold(0.dp, Dp::plus)

private const val PEEK_MIN = 0.3f
private const val PEEK_MAX = 0.7f

/** Halvings of the room to share: enough to land within a hundredth of a dp. */
private const val SHARE_STEPS = 32

/** What widths may be scaled by to show a cut column: the least change first, narrower before wider. */
private val SCALES = listOf(1f) + (1..15).flatMap { listOf(1f - it * 0.02f, 1f + it * 0.02f) }

internal fun ASTNode.cells(): List<ASTNode> = children.filter { it.type == GFMTokenTypes.CELL }

/** How many columns [table] has: its header's cells, as the library counts them. */
internal fun tableColumns(table: ASTNode): Int = table.findChildOfType(GFMElementTypes.HEADER)?.cells()?.size ?: 0
