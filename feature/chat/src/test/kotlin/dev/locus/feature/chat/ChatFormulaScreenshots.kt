package dev.locus.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import dev.locus.core.designsystem.Spacing
import dev.locus.core.screenshot.ScreenshotTest
import org.junit.Test

/** Formulas inside a sentence: the line with a tall one grows, and the lines after it don't (#896). */
class ChatFormulaScreenshots : ScreenshotTest() {
    private val formula = "$" + "x = \\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a}" + "$"
    private val reply = """
        |## The formula $formula in a heading that goes on below
        |
        |Inline math: the quadratic formula is $formula, and Euler's identity is $${"e^{i\\pi} + 1 = 0"}$. More words follow, so that there is a line or two below it as well.
        |
        |- A short point
        |- A point with $formula in it, and enough words after it to need a second line
        |- The last point
        |
        |1. $formula stands first here
        |2. A short one
        |
        |> A quote with $${"\\sum_{i=1}^{n} x_i"}$ in it, and enough words after it to need a second line
    """.trimMargin()

    @Test
    fun sentence() = snap("formula-sentence", heightDp = 1100) {
        Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.lg)) {
            AssistantMarkdown(reply)
            ThoughtMarkdown("A thought about $formula, which goes on for a while so that it needs a second and a third line here.")
        }
    }
}
