package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A formula inside a sentence stays within its own line, however tall it is (#896). */
@RunWith(RobolectricTestRunner::class)
// Native graphics, so text and formulas have their real sizes.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h1400dp-mdpi")
class FormulaRoomTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
        RuntimeEnvironment.setFontScale(1f)
    }

    private fun layouts(markdown: String, thought: Boolean = false): List<TextLayoutResult> {
        scenario?.close()
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme { Column(Modifier.padding(top = 72.dp).background(MaterialTheme.colorScheme.background)) { if (thought) ThoughtMarkdown(markdown) else AssistantMarkdown(markdown) } }
            }
        }
        compose.waitForIdle()
        val nodes = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes()
        return nodes.flatMap { node -> mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) } }
    }

    /** Each formula that leaves its line, with by how much it does above and below. */
    private fun outside(layouts: List<TextLayoutResult>): List<String> = layouts.flatMap { text ->
        text.layoutInput.placeholders.mapIndexedNotNull { i, placeholder ->
            val rect = text.placeholderRects[i] ?: return@mapIndexedNotNull "not shown"
            val line = text.getLineForOffset(placeholder.start)
            val above = text.getLineTop(line) - rect.top
            val below = rect.bottom - text.getLineBottom(line)
            "line $line: $above px above, $below px below".takeIf { above > 1f || below > 1f }
        }
    }

    private val tall = "$" + "x = \\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a}" + "$"
    private val sentence = "Inline math: the quadratic formula is $tall, and Euler's identity is \$e^{i\\pi} + 1 = 0\$. Then more words follow, so that there is a line below it too."

    private val places = mapOf(
        "paragraph" to sentence, "list" to "- First\n- $sentence\n- Last", "numbered" to "1. $sentence\n2. Last",
        "quote" to "> $sentence", "table" to "| A | B |\n|---|---|\n| \$\\frac{\\frac{a}{b}}{c}\$ | two |", "heading" to "## About $tall here and on the next line",
    )

    @Test
    fun `a tall formula stays in its line wherever it stands`() {
        val problems = places.flatMap { (place, text) ->
            val shown = layouts(text)
            assertTrue(shown.any { it.placeholderRects.isNotEmpty() }, "$place shows a formula")
            outside(shown).map { "$place: $it" }
        } + outside(layouts(sentence, thought = true)).map { "thought: $it" }
        assertEquals(emptyList(), problems)
    }

    @Test
    fun `at a large font size too`() {
        RuntimeEnvironment.setFontScale(2f)
        assertEquals(emptyList(), outside(layouts(sentence)))
    }

    /** The height of each line of the text with a formula in it. */
    private fun List<TextLayoutResult>.lineHeights(): List<Float> =
        first { it.placeholderRects.isNotEmpty() }.let { text -> (0 until text.lineCount).map { text.getLineBottom(it) - text.getLineTop(it) } }

    @Test
    fun `only the line with the tall formula grows`() {
        val small = "$" + "x" + "$"
        val texts = (places - "table") + mapOf(
            "thought" to sentence,
            "bold" to "**About $tall here**, *and then a lot of words that need the next line and the one after it too, so it has three*",
            "Chinese" to "这个公式 $tall 是二次方程的求根公式，后面还有很多文字，这样它的下面还会有一行，再下面也还有一行文字，可以看出行高。",
            "Arabic" to "الصيغة $tall هي حل المعادلة التربيعية وبعدها كلمات كثيرة حتى يكون تحتها سطر آخر ثم سطر آخر أيضا في النص",
        )
        val wrong = texts.mapNotNull { (place, text) ->
            val plain = layouts(text.replace(tall, small), thought = place == "thought").lineHeights()
            val grown = layouts(text, thought = place == "thought").lineHeights()
            "$place: $grown, $plain with a small formula".takeIf { grown.last() != plain.last() || grown.count { it > plain.last() + 1f } != 1 }
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `the words around a formula stay as written`() {
        val text = layouts("A \\*b\\* $tall then **c d**, and g-h. $tall").first { it.placeholderRects.isNotEmpty() }.layoutInput.text.text
        assertEquals("A *b* $tall then c d, and g-h. $tall", text)
    }
}
