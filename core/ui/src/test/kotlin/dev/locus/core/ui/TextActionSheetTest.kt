package dev.locus.core.ui

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.SelectedText
import dev.locus.core.agent.TextAction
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
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The result sheet leads with what the text is for: Replace where the field takes it, else Copy (docs/design/everyday-tools.md). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h900dp")
class TextActionSheetTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val taken = mutableListOf<String>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val on = object : TextActionCallbacks {
        override fun run(action: TextAction) = Unit
        override fun pickLanguage() = Unit
        override fun chooseLanguage(language: TranslateLanguage) = Unit
        override fun ask() = Unit
        override fun cancel() = Unit
        override fun back() = Unit
        override fun replace(text: String) { taken += "replace $text" }
        override fun copy(text: String) { taken += "copy $text" }
        override fun share(text: String) { taken += "share $text" }
        override fun openSettings() = Unit
        override fun dismiss() = Unit
    }

    private fun show(editable: Boolean, step: TextActionStep = TextActionStep.Done(TextAction.FIX_GRAMMAR, "I have a dog.")) {
        val ui = TextActionUi(
            SelectedText("i has a dog", 11), editable = editable, language = TranslateLanguage("es"),
            languages = TranslateLanguage.choices(Locale.ENGLISH), step = step,
        )
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { TextActionSheet(ui, on) } }
        }
    }

    private fun bounds(label: String) = compose.onNodeWithText(label).getUnclippedBoundsInRoot()

    @Test
    fun `where the field takes the text back, Replace leads beside Copy, with Share under them`() {
        show(editable = true)
        assertEquals(bounds("Copy").top, bounds("Replace").top)
        assertTrue(bounds("Copy").left < bounds("Replace").left)
        assertTrue(bounds("Share").top >= bounds("Replace").bottom)
        compose.onNodeWithText("Replace").performClick()
        compose.onNodeWithText("Copy").performClick()
        compose.onNodeWithText("Share").performClick()
        assertEquals(listOf("replace I have a dog.", "copy I have a dog.", "share I have a dog."), taken)
    }

    @Test
    fun `a field that can't be written to has Copy in that place, and no Replace`() {
        show(editable = false)
        compose.onNodeWithText("Replace").assertDoesNotExist()
        assertEquals(bounds("Share").top, bounds("Copy").top)
        assertTrue(bounds("Share").left < bounds("Copy").left)
    }

    @Test
    @Config(qualifiers = "w360dp-h1800dp")
    fun `at the largest font Change keeps its word whole`() {
        RuntimeEnvironment.setFontScale(2f)
        show(editable = true, step = TextActionStep.Choose)
        val text = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Change", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(text)
        val word = text.single()
        assertEquals(1, word.lineCount)
        assertTrue(word.multiParagraph.maxIntrinsicWidth <= word.size.width)
    }
}
