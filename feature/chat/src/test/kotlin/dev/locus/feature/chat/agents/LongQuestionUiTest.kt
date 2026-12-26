package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.tools.QuestionAnswer
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.acp.AcpElicitAnswer
import dev.locus.core.data.acp.AcpElicitField
import dev.locus.core.data.acp.AcpElicitOption
import dev.locus.core.data.acp.AcpElicitValue
import dev.locus.core.data.acp.AcpElicitation
import dev.locus.core.data.acp.ExternalQuestion
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.ui.QuestionCard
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A long question on both question cards (#976), at 200 % font on a 360dp phone: all of it can be read, and answered. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class LongQuestionUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val long = (1..15).joinToString("\n") { "Line $it of the question" }

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        RuntimeEnvironment.setFontScale(2f)
    }

    @After
    fun closeHost() {
        scenario?.close()
        RuntimeEnvironment.setFontScale(1f)
    }

    /** As the dock shows its cards: in a column that scrolls. */
    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.host(content) }
        compose.waitForIdle()
    }

    /** One place in the code for both, as in the app: what's saved is found by where it was. */
    private fun ComponentActivity.host(content: @Composable () -> Unit) =
        setContent { LocusTheme(darkTheme = false) { Column(Modifier.height(480.dp).verticalScroll(rememberScrollState())) { content() } } }

    private fun layoutOf(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.single()
    }

    @Test
    fun `Show all opens the whole question with its line breaks, and the answers stay usable`() {
        val answers = mutableListOf<QuestionAnswer>()
        show { QuestionCard(UserQuestion("c", "q", long, options = listOf("Yes", "No")), onAnswer = { _, a -> answers += a }) }
        assertTrue(layoutOf(long).hasVisualOverflow)
        compose.onNodeWithText("Show all").performScrollTo().performClick()
        compose.waitForIdle()
        val whole = layoutOf(long)
        assertFalse(whole.hasVisualOverflow)
        assertTrue(whole.lineCount >= 15, "${whole.lineCount} lines")
        compose.onNodeWithText("Show less").assertExists()
        compose.onNodeWithText("Yes").performScrollTo().performClick()
        assertEquals(listOf("Yes"), answers.single().chosen)
    }

    @Test
    fun `a question that fits has nothing to open`() {
        show { QuestionCard(UserQuestion("c", "q", "Go on?", options = listOf("Yes")), onAnswer = { _, _ -> }) }
        compose.onAllNodesWithText("Show all").assertCountEquals(0)
    }

    @Test
    fun `an option longer than the card is shown whole`() {
        val option = "Keep the old server running until every end-to-end test passes on the new one, then remove it"
        show { QuestionCard(UserQuestion("c", "q", "How?", options = listOf(option, "Stop")), onAnswer = { _, _ -> }) }
        assertFalse(layoutOf(option).hasVisualOverflow)
    }

    @Test
    fun `a collapsed card keeps what was picked and typed, and still says the whole question to TalkBack`() {
        val answers = mutableListOf<QuestionAnswer>()
        show { QuestionCard(UserQuestion("c", "q", long, options = listOf("Tests", "Docs"), multi = true), onAnswer = { _, a -> answers += a }) }
        compose.onNodeWithText("Docs").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Collapse question").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Docs").assertCountEquals(0)
        assertEquals(1, layoutOf(long).lineCount)
        compose.onNodeWithContentDescription("Expand question").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Send").performScrollTo().performClick()
        assertEquals(listOf("Docs"), answers.single().chosen)
    }

    @Test
    fun `an agent's form shows its whole message and every option's description, and keeps its values when collapsed`() {
        val described = "Runs as a server beside the app, needs a backup of its own, and copes with several writers at once"
        val question = ExternalQuestion(
            1,
            AcpElicitation(
                AcpElicitation.Mode.FORM, long, sessionId = "s1",
                fields = listOf(
                    AcpElicitField.Choice("db", "Database", options = listOf(AcpElicitOption("pg", "PostgreSQL", described), AcpElicitOption("sqlite", "SQLite", "One file"))),
                    AcpElicitField.Text("why", "Why"),
                ),
            ),
        )
        val sent = mutableListOf<AcpElicitAnswer>()
        show { ExternalQuestionCard(question, "Claude", ExternalQuestionActions(onAnswer = { _, a -> sent += a })) }
        // Neither is picked, and both are described in full.
        assertFalse(layoutOf(described).hasVisualOverflow)
        compose.onNodeWithText("One file", substring = true).assertExists()
        assertTrue(layoutOf(long).hasVisualOverflow)
        compose.onNodeWithText("Show all").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse(layoutOf(long).hasVisualOverflow)

        compose.onNodeWithText("SQLite", substring = true).performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("small")
        compose.onNodeWithContentDescription("Collapse question").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("Send").assertCountEquals(0)
        compose.onNodeWithContentDescription("Expand question").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("SQLite", substring = true).performScrollTo().assertIsSelected()
        compose.onNodeWithText("Send").performScrollTo().performClick()
        val content = (sent.single() as AcpElicitAnswer.Accept).content
        assertEquals(mapOf("db" to AcpElicitValue.Text("sqlite"), "why" to AcpElicitValue.Text("small")), content)
    }

    /** The phone is turned: the activity, and what's remembered in it, is made again. */
    private fun turn(content: @Composable () -> Unit) {
        scenario!!.recreate().onActivity { it.host(content) }
        compose.waitForIdle()
    }

    @Test
    fun `ticks on Locus's question stay when the phone is turned`() {
        val answers = mutableListOf<QuestionAnswer>()
        val card = @Composable { QuestionCard(UserQuestion("c", "q", "What?", options = listOf("Tests", "Docs"), multi = true), onAnswer = { _, a -> answers += a }) }
        show(card)
        compose.onNodeWithText("Docs").performScrollTo().performClick()
        turn(card)
        compose.onNodeWithText("Send").performScrollTo().performClick()
        assertEquals(listOf("Docs"), answers.single().chosen)
    }

    @Test
    fun `an agent's form stays filled in when the phone is turned, and voice's answer doesn't undo a change`() {
        val choice = AcpElicitField.Choice("db", "Database", options = listOf(AcpElicitOption("pg", "PostgreSQL"), AcpElicitOption("sqlite", "SQLite")))
        val question = ExternalQuestion(1, AcpElicitation(AcpElicitation.Mode.FORM, "Which?", sessionId = "s1", fields = listOf(choice, AcpElicitField.Text("why", "Why"))))
        val sent = mutableListOf<AcpElicitAnswer>()
        val forms = QuestionForms()
        val spoken = VoiceSuggestion(1, VoiceFill(mapOf("db" to AcpElicitValue.Text("pg")), said = "PostgreSQL"))
        val card = @Composable { ExternalQuestionCard(question, "Claude", ExternalQuestionActions(onAnswer = { _, a -> sent += a }, forms = forms), suggested = spoken) }
        show(card)
        compose.onNodeWithText("SQLite", substring = true).performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("small")
        turn(card)
        compose.onNodeWithText("Send").performScrollTo().performClick()
        assertEquals(mapOf("db" to AcpElicitValue.Text("sqlite"), "why" to AcpElicitValue.Text("small")), (sent.single() as AcpElicitAnswer.Accept).content)
        // Answered: nothing of it is kept.
        val before = forms.of(question, null)
        forms.keep(emptySet())
        assertTrue(before !== forms.of(question, null))
    }
}
