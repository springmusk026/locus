package dev.locus.feature.chat

import androidx.compose.ui.semantics.SemanticsActions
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
    fun `a column is as wide as its widest formula, and the others share a narrower one`() {
        val shown = cells("| A | B | C |\n|---|---|---|\n| 1 | $formula | 3 |")
        val rect = assertNotNull(shown[4].placeholderRects.single(), "the formula is shown")
        assertTrue(rect.width <= shown[4].layoutInput.constraints.maxWidth, "$rect in ${shown[4].layoutInput.constraints}")
        assertTrue(shown.none { it.cut() })
        assertEquals(shown[3].layoutInput.constraints.maxWidth, shown[5].layoutInput.constraints.maxWidth)
        assertTrue(shown[3].layoutInput.constraints.maxWidth < shown[4].layoutInput.constraints.maxWidth)
        assertEquals(shown[4].layoutInput.constraints.maxWidth, shown[1].layoutInput.constraints.maxWidth, "the header's cell lines up")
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
