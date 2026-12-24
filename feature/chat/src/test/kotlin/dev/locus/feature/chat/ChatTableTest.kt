package dev.locus.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A table's cells show all they hold, on a phone's width (#914). */
@RunWith(RobolectricTestRunner::class)
// Native graphics, so text and formulas have their real sizes.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h1400dp-mdpi")
class ChatTableTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private val formula = "$" + "x = \\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a} + \\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a}" + "$"
    private val sentence = "It downloads every dependency again on each run"

    /** Each cell as it was laid out, in reading order. */
    private fun cells(markdown: String, still: Boolean = false): List<TextLayoutResult> {
        host.show { if (still) ShareMarkdown(markdown) else AssistantMarkdown(markdown) }
        return layouts()
    }

    private fun layouts(): List<TextLayoutResult> {
        compose.waitForIdle()
        val nodes = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes()
        return nodes.flatMap { node -> mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) } }
    }

    private fun TextLayoutResult.cut() = hasVisualOverflow || (0 until lineCount).any { isLineEllipsized(it) }

    @Test
    fun `a sentence in a cell wraps instead of ending in dots`() {
        val shown = cells("| Step | Why |\n|---|---|\n| Install | $sentence |")
        assertEquals(listOf("Step", "Why", "Install", sentence), shown.map { it.layoutInput.text.text.trim() })
        assertTrue(shown.last().lineCount > 1)
        assertTrue(shown.none { it.cut() })
    }

    @Test
    fun `a column is as wide as its widest formula, and the others stay narrow`() {
        val shown = cells("| A | B | C |\n|---|---|---|\n| 1 | $formula | 3 |")
        val rect = assertNotNull(shown[4].placeholderRects.single(), "the formula is shown")
        assertTrue(rect.width <= shown[4].layoutInput.constraints.maxWidth, "$rect in ${shown[4].layoutInput.constraints}")
        assertTrue(shown.none { it.cut() })
        assertTrue(shown[3].room() < shown[4].room() / 4 && shown[5].room() < shown[4].room() / 4)
        assertEquals(shown[4].layoutInput.constraints.maxWidth, shown[1].layoutInput.constraints.maxWidth, "the header's cell lines up")
    }

    private fun TextLayoutResult.room() = layoutInput.constraints.maxWidth

    /** Whether a line ends inside a word. */
    private fun TextLayoutResult.breaksWord(): Boolean = (0 until lineCount - 1).any { line ->
        val text = layoutInput.text.text
        val end = getLineEnd(line)
        text[end - 1].isLetter() && text[end].isLetter()
    }

    @Test
    fun `a column of digits is narrow, a column of sentences gets the room`() {
        val shown = cells(TableSamples.ANIMALS)
        val (legs, eats, care) = shown.drop(5).map { it.room() }
        assertTrue(legs < eats && eats < care, "$legs $eats $care")
        assertTrue(care > 2 * legs, "$legs $care")
        assertTrue(shown.none { it.cut() || it.breaksWord() })
        // 360 dp hold it all: it doesn't scroll.
        assertTrue(compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy)).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `a table too wide to read at once scrolls`() {
        val shown = cells(TableSamples.SIX)
        assertTrue(shown.none { it.cut() || it.breaksWord() })
        assertEquals(1, compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy)).fetchSemanticsNodes().size)
    }

    @Test
    fun `cells start at the row's top, and TalkBack hears the header and each cell's place`() {
        host.show { AssistantMarkdown(TableSamples.ANIMALS) }
        val cells = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.CollectionItemInfo), useUnmergedTree = true).fetchSemanticsNodes()
        val rows = cells.groupBy { it.config[SemanticsProperties.CollectionItemInfo].rowIndex }
        assertEquals(listOf(0, 1, 2, 3), rows.keys.toList())
        rows.forEach { (row, inRow) ->
            assertEquals(listOf(0, 1, 2, 3), inRow.map { it.config[SemanticsProperties.CollectionItemInfo].columnIndex })
            assertEquals(1, inRow.map { it.positionInRoot.y }.toSet().size, "row $row")
            assertTrue(inRow.all { (SemanticsProperties.Heading in it.config) == (row == 0) })
        }
    }

    @Test
    fun `a row still short of cells keeps them under their headers`() {
        host.show { StreamingAssistantMarkdown(TableSamples.ANIMALS.substringBefore(" and greens")) }
        val cells = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.CollectionItemInfo), useUnmergedTree = true).fetchSemanticsNodes()
        val lefts = cells.groupBy({ it.config[SemanticsProperties.CollectionItemInfo].rowIndex }, { it.positionInRoot.x })
        assertEquals(lefts.getValue(0).take(3), lefts.getValue(2))
    }

    @Test
    fun `a finished table looks the same while the reply streams and once it's saved`() {
        TableSamples.all.forEach { table ->
            val text = "$table\nDone."
            var streaming by mutableStateOf(true)
            host.show { if (streaming) StreamingAssistantMarkdown(text) else AssistantMarkdown(text) }
            val live = layouts().map { it.room() }
            streaming = false
            compose.waitForIdle()
            assertEquals(live, layouts().map { it.room() })
            host.close()
        }
    }

    @Test
    fun `in a picture, which can't scroll, a formula too wide shows its source`() {
        val shown = cells("| A | B | C |\n|---|---|---|\n| $formula | \$x\$ | 3 |", still = true)
        assertTrue("\\frac" in shown[3].layoutInput.text.text)
        assertTrue(shown[3].placeholderRects.isEmpty())
        assertNotNull(shown[4].placeholderRects.single(), "a small one is still typeset")
        assertTrue(shown.none { it.cut() })
    }
}
