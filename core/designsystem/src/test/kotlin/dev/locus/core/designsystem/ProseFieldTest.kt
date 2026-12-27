package dev.locus.core.designsystem

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What is typed in a [ProseField] reads in its own direction; its label and notes follow the screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ProseFieldTest {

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
    }

    private fun show(direction: LayoutDirection, content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme { CompositionLocalProvider(LocalLayoutDirection provides direction) { Column { content() } } } }
        }
        compose.waitForIdle()
    }

    private fun showField(direction: LayoutDirection, text: String, singleLine: Boolean = false) = show(direction) {
        var value by rememberSaveable { mutableStateOf(text) }
        ProseField(value, { value = it }, label = LABEL, supportingText = NOTE, singleLine = singleLine)
    }

    private fun field() = compose.onNode(hasSetTextAction())

    private fun laidOut(): TextLayoutResult {
        val out = mutableListOf<TextLayoutResult>()
        field().fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(out)
        return out.single()
    }

    /** Which side line [line] touches. */
    private fun side(line: Int): String = laidOut().let {
        val left = it.getLineLeft(line) <= 2f
        val right = it.getLineRight(line) >= it.size.width - 2f
        if (left == right) "both or neither: ${it.getLineLeft(line)}..${it.getLineRight(line)} of ${it.size.width}" else if (left) "left" else "right"
    }

    private fun direction(offset: Int) = laidOut().getParagraphDirection(offset)

    @Test
    fun `Arabic in an English app reads from the right, on one line and on several`() {
        for (singleLine in listOf(true, false)) {
            showField(LayoutDirection.Ltr, ARABIC, singleLine)
            assertEquals(ResolvedTextDirection.Rtl, direction(0))
            assertEquals("right", side(0))
            // The full stop ends the sentence: it is at its left.
            assertTrue(laidOut().getBoundingBox(ARABIC.lastIndex).left < laidOut().getBoundingBox(0).left)
            scenario?.close()
        }
    }

    @Test
    fun `English in an Arabic app reads from the left, on one line and on several`() {
        for (singleLine in listOf(true, false)) {
            showField(LayoutDirection.Rtl, ENGLISH, singleLine)
            assertEquals(ResolvedTextDirection.Ltr, direction(0))
            assertEquals("left", side(0))
            assertTrue(laidOut().getBoundingBox(ENGLISH.lastIndex).left > laidOut().getBoundingBox(0).left)
            scenario?.close()
        }
    }

    @Test
    fun `each paragraph reads its own way`() {
        for (screen in LayoutDirection.entries) {
            showField(screen, "$ARABIC\n$ENGLISH\n$ARABIC")
            assertEquals(listOf("right", "left", "right"), (0..2).map(::side), "$screen")
            scenario?.close()
        }
    }

    @Test
    fun `an empty field and one with only digits keep the screen's direction, and clearing it goes back to it`() {
        for (screen in LayoutDirection.entries) {
            showField(screen, "")
            val start = if (screen == LayoutDirection.Rtl) laidOut().size.width.toFloat() else 0f
            assertEquals(start, laidOut().getCursorRect(0).left, 3f, "$screen, empty")
            field().performTextInput("12")
            assertEquals(if (screen == LayoutDirection.Rtl) "right" else "left", side(0), "$screen, digits")
            field().performTextReplacement(if (screen == LayoutDirection.Rtl) ENGLISH else ARABIC)
            field().performTextReplacement("")
            assertEquals(start, laidOut().getCursorRect(0).left, 3f, "$screen, cleared")
            scenario?.close()
        }
    }

    @Test
    fun `the label and the note stay at the screen's start`() {
        for ((screen, text) in listOf(LayoutDirection.Ltr to ARABIC, LayoutDirection.Rtl to ENGLISH)) {
            showField(screen, text)
            for (words in listOf(LABEL, NOTE)) {
                val bounds = compose.onNodeWithText(words, useUnmergedTree = true).getUnclippedBoundsInRoot()
                assertTrue(if (screen == LayoutDirection.Ltr) bounds.left.value < 40f else bounds.right.value > 320f, "$words, $screen: $bounds")
            }
            scenario?.close()
        }
    }

    @Test
    fun `the cursor starts where each paragraph does`() {
        showField(LayoutDirection.Ltr, "$ENGLISH\n$ARABIC")
        val layout = laidOut()
        assertEquals(0f, layout.getCursorRect(0).left, 3f)
        assertEquals(layout.size.width.toFloat(), layout.getCursorRect(ENGLISH.length + 1).left, 3f)
        // Typing on goes to the left of what is there.
        assertEquals(layout.getLineLeft(1), layout.getCursorRect(layout.layoutInput.text.length).left, 3f)
    }

    /** A selection over both paragraphs has a handle under each end: the English one's at its left, the Arabic one's end at its left too. */
    @Test
    fun `the selection handles sit at the ends of mixed text`() {
        showField(LayoutDirection.Ltr, "$ENGLISH\n$ARABIC")
        val end = ENGLISH.length + 1 + ARABIC.length
        field().performClick() // Handles show for a finger, in a field that has the focus.
        compose.waitForIdle()
        // As TalkBack selects: the test API's own selection leaves the handles out.
        field().performSemanticsAction(SemanticsActions.SetSelection) { it(0, end, false) }
        compose.waitForIdle()
        assertEquals(TextRange(0, end), field().fetchSemanticsNode().config.getOrNull(SemanticsProperties.TextSelectionRange))
        val layout = laidOut()
        val expected = setOf(layout.getCursorRect(0).bottomLeft, layout.getCursorRect(end).bottomLeft)
        val handles = handlePositions()
        assertEquals(2, handles.size, "$handles")
        for (at in expected) assertTrue(handles.any { (it - at).getDistance() < HANDLE_SLACK }, "$at in $handles")
    }

    /** Where the selection handles point, in the field's text. Compose keeps the key to itself, so it's found by its name. */
    private fun handlePositions(): List<Offset> {
        val isHandle = SemanticsMatcher("is a selection handle") { node -> node.config.any { it.key.name == "SelectionHandleInfo" } }
        return compose.onAllNodes(isHandle).fetchSemanticsNodes().map { node ->
            val info = node.config.first { it.key.name == "SelectionHandleInfo" }.value.toString()
            val (x, y) = Regex("""Offset\((-?[\d.]+), (-?[\d.]+)\)""").find(info)!!.destructured
            Offset(x.toFloat(), y.toFloat())
        }
    }

    @Test
    fun `a field for code stays left to right in an Arabic app`() {
        show(LayoutDirection.Rtl) { OutlinedTextField("مشروع/run.sh --all.", {}, textStyle = LocusType.code) }
        assertEquals(ResolvedTextDirection.Ltr, direction(0))
    }

    private companion object {
        const val ARABIC = "أخبار الصباح (باختصار)."
        const val ENGLISH = "Morning news (short)."
        const val LABEL = "Task"
        const val NOTE = "A note"
        const val HANDLE_SLACK = 6f
    }
}
