package dev.locus.core.markdown

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The columns' widths from what they hold ([columnWidths]), and what they hold as a table is written ([TableNeeds]). */
class TableWidthsTest {
    private val sizing = TableSizing(1f, 16.dp)

    private fun need(line: Int, word: Int = minOf(line, 50)) = sizing.need(ColumnNeed(CellSize(line.dp, word.dp)))

    private fun widths(viewport: Int, vararg needs: ColumnNeed, scrolls: Boolean = true) = columnWidths(viewport.dp, needs.toList(), sizing, scrolls)

    private fun assertFills(viewport: Int, widths: List<Dp>) = assertEquals(viewport.toFloat(), widths.total().value, 0.1f)

    @Test
    fun `short columns take what they need and long ones share the rest`() {
        val widths = widths(379, need(50), need(36), need(105), need(560))
        assertFills(379, widths)
        // Rounded up to a step of 8, and the padding.
        assertEquals(listOf(72.dp, 56.dp), widths.take(2))
        assertTrue("$widths", widths[3] > widths[2] && widths[2] > widths[0])
    }

    @Test
    fun `a table of short cells keeps its columns together, and the last one takes the rest`() {
        assertEquals(listOf(80.dp, 56.dp, 192.dp), widths(328, need(60), need(36), need(24)))
    }

    @Test
    fun `columns that can't be read side by side scroll, one of them cut at the edge`() {
        for (viewport in 300..390 step 3) {
            val widths = widths(viewport, need(400), need(30), need(500), need(300), need(90))
            assertTrue("$viewport: $widths", widths.total() > viewport.dp)
            assertTrue("$viewport: $widths", cutPart(viewport.dp, widths) in 0.3f..0.7f)
            assertTrue("$viewport: $widths", widths.all { it <= viewport.dp * 0.8f })
        }
    }

    @Test
    fun `later rows with longer text don't turn a table that fits into one that scrolls, a long word does`() {
        fun later(line: Int, word: Int) = sizing.need(ColumnNeed(CellSize(line.dp, word.dp), first = CellSize(30.dp, 30.dp)))
        assertFills(328, widths(328, later(400, 40), later(300, 60), later(500, 60), later(300, 60)))
        assertTrue(widths(328, later(400, 140), later(300, 60), later(500, 60), later(300, 60)).total() > 328.dp)
    }

    @Test
    fun `a longer word takes a little from the other columns, not a lot at once`() {
        fun table(word: Int) = widths(328, need(60, 58), need(36), need(190, 50), need(560, word))
        (60..150).zipWithNext().forEach { (a, b) ->
            val (was, now) = table(a) to table(b)
            if (now.total() <= 328.5.dp) was.zip(now).forEach { (x, y) -> assertTrue("$a: $was $now", (y - x).value in -2f..2f) }
        }
    }

    @Test
    fun `many short columns scroll with one of them cut`() {
        val widths = widths(328, *Array(8) { need(40) })
        assertTrue("$widths", cutPart(328.dp, widths) in 0.3f..0.7f)
        assertTrue("$widths", widths.all { it >= 56.dp })
    }

    @Test
    fun `no column is narrower than its longest word, or formula, unless a picture has no room for it`() {
        assertTrue(widths(328, need(400, word = 175), need(300, word = 90))[0] >= 191.dp)
        assertTrue(widths(328, need(500, word = 500), need(20))[0] >= 516.dp)
        val still = widths(328, need(500, word = 500), need(20), scrolls = false)
        assertFills(328, still)
        assertFills(328, widths(328, *Array(8) { need(300) }, scrolls = false))
    }

    /** Eight dp a character, as the fake text measure of the tests below. */
    private class Written(private val columns: Int) {
        private val needs = TableNeeds(columns)
        val measured = ArrayList<String>()

        fun read(text: String, growing: Boolean = true): List<ColumnNeed>? {
            val table = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(text).children.firstOrNull { it.type == GFMElementTypes.TABLE } ?: return null
            return needs.read(table, growing) { cell: ASTNode, _, _ ->
                val shown = cell.getTextInNode(text).trim().toString()
                measured += shown
                CellSize((shown.length * 8).dp, (shown.split(' ').maxOf { it.length } * 8).dp)
            }
        }
    }

    private val animals = "| Animal | Legs | What it eats | Care notes |\n|---|---|---|---|\n" +
        "| Cat | 4 | Meat and fish | Needs a litter tray that is cleaned every single day |\n" +
        "| Hen | 2 | Grain | Shut the coop at dusk, or a fox gets in |\n" +
        "| Elephant | 4 | Leaves, bark and a lot of grass | Better left to a zoo |\n"

    @Test
    fun `columns change only when a cell is finished, and only grow after the first row`() {
        val table = Written(4)
        val firstRowEnds = animals.indexOf("| Hen")
        var before: List<ColumnNeed>? = null
        var changes = 0
        for (end in 1..animals.length) {
            val now = table.read(animals.take(end)) ?: continue
            val was = before
            // The first row's cells move their columns by [TableSizing.weight] too: the streamed renders check those.
            if (was != null && was.map { it.size } != now.map { it.size }) {
                changes++
                assertTrue("at $end, after '${animals.take(end).takeLast(20)}'", animals[end - 1] == '|')
                if (end > firstRowEnds + 1) now.zip(was).forEach { (n, w) -> assertTrue(n.size.line >= w.size.line && n.size.word >= w.size.word) }
            }
            before = now
        }
        // The first row's two cells longer than their headers, then "Grain" (a longer word), "Elephant" and "Leaves, bark…".
        assertEquals(5, changes)
        val whole = table.read(animals, growing = false)
        assertEquals(64.dp, whole!![0].size.line)
        assertEquals("as read all at once", Written(4).read(animals, growing = false), whole)
    }

    @Test
    fun `a first cell being written widens its column a few times at most, and never narrows it`() {
        val cell = "Needs a litter tray that is cleaned every single day and a visit to the vet once a year, or twice when it is old"
        val table = Written(3)
        val text = "| A | B | C |\n|---|---|---|\n| Meat and fish, some grass | 4 | $cell |"
        val widths = (text.indexOf(cell) + 1..text.length).map { end -> columnWidths(328.dp, table.read(text.take(end))!!.map(sizing::need), sizing) }
        val moves = widths.zipWithNext().filter { (was, now) -> was != now }
        assertTrue("$moves", moves.size in 1..5)
        assertTrue("$moves", moves.dropLast(1).all { (was, now) -> now[2] >= was[2] })
    }

    @Test
    fun `each cell is measured once, however many tokens a long table comes in`() {
        val table = Written(2)
        val text = "| Name | Note |\n|---|---|\n" + (1..200).joinToString("") { "| n$it | some words about $it |\n" }
        for (end in text.indexOf("| n2 ")..text.length step 3) table.read(text.take(end))
        table.read(text, growing = false)
        assertEquals(402, table.measured.size)
        assertEquals(402, table.measured.toSet().size)
    }

    @Test
    fun `rows with cells missing or too many are read`() {
        val needs = Written(2).read("| A | B |\n|---|---|\n| 1 |\n| 2 | 3 | 4444 |\n", growing = false)
        assertEquals(listOf(8.dp, 8.dp), needs!!.map { it.size.line })
    }
}
