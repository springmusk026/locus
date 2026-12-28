package dev.locus.feature.chat.agents

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.acp.AcpCommand
import dev.locus.core.data.acp.AgentCatalog
import dev.locus.core.data.acp.ExternalChatState
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.ExternalTranscript
import dev.locus.core.data.acp.ExternalWhere
import dev.locus.core.data.repository.PromptRepository
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.SavedPrompt
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.feature.chat.ComposerPromptsViewModel
import dev.locus.feature.chat.rememberComposerPrompts
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The user's saved prompts in a coding agent's chat (docs/design/saved-prompts.md, "In a coding agent's chat"): the whole
 * screen with the composers' own [ComposerPromptsViewModel], from `/` or + to the text in the box.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class AgentPromptsUiTest {
    @get:Rule(order = 0) val main = MainDispatcherRule()
    @get:Rule(order = 1) val tmp = TemporaryFolder()
    @get:Rule(order = 2) val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val claude = AgentCatalog.builtIn.first { it.id == "claude-acp" }
    private val header = ExternalChatHeader("Fix the build", claude, ExternalWhere.Phone("app"))
    private val sent = mutableListOf<String>()

    private val ready = ExternalChatState(
        phase = ExternalPhase.Ready,
        transcript = ExternalTranscript(listOf(ExternalItem.User("u0", "Fix the build", 0)), next = 1),
        commands = listOf(AcpCommand("review", "Review the changes"), AcpCommand("btw", "Ask aside"), AcpCommand("security-review", "Look for security problems")),
    )

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(vararg prompts: Pair<String, String>, state: ExternalChatState = ready) {
        val repository = PromptRepository(AgentHome(tmp.newFolder()), main.dispatcher)
        runBlocking { repository.addAll(prompts.map { (name, text) -> SavedPrompt("", name, text) }) }
        val vm = main.own(ComposerPromptsViewModel(repository))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { activity ->
            activity.setContent {
                LocusTheme(darkTheme = false) {
                    ExternalChatScreen(
                        header, true, state, emptyMap(), null, ExternalChatActions(onSend = { sent += it; true }),
                        prompts = rememberComposerPrompts(vm),
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private val box: SemanticsNodeInteraction get() = compose.onNode(hasSetTextAction())

    private fun type(text: String) {
        box.performTextReplacement(text)
        compose.waitForIdle()
    }

    private fun tap(node: SemanticsNodeInteraction) {
        node.performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    /** The composer's +; the chat's own menu, at the top, has the same words. */
    private fun openMore() = tap(compose.onAllNodesWithContentDescription("More options").onLast())

    private fun assertBox(text: String) {
        assertEquals(text, box.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        assertEquals(emptyList(), sent, "a pick sent something")
    }

    private fun top(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y

    @Test
    fun `the agent's commands come first, saved prompts under their own heading`() {
        show("Security notes" to "List the risks.")
        type("/sec")
        assertTrue(top("/security-review") < top("Saved prompts"))
        assertTrue(top("Saved prompts") < top("Security notes"))
        assertTrue(compose.onNodeWithText("Saved prompts").fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
    }

    @Test
    fun `a prompt named like one of the agent's commands gives way in the list, and stays in the picker`() {
        show("Review" to "Review my essay.", "Security review" to "Check my passwords.", "Review notes" to "Tidy these notes.", "Review ملاحظات" to "Notes.")
        type("/rev")
        compose.onNodeWithText("/review").assertExists()
        compose.onNodeWithText("Review notes").assertExists()
        compose.onAllNodesWithText("Review").assertCountEquals(0)
        // Another script in the name makes it another name.
        compose.onNodeWithText("Review ملاحظات").assertExists()
        // With `-` for its spaces too: "/security-review" is the agent's.
        compose.onAllNodesWithText("Security review").assertCountEquals(0)
        // The search that didn't find it goes, as it does for a pick from the list.
        openMore()
        tap(compose.onNodeWithText("Insert a prompt"))
        tap(compose.onNodeWithText("Review"))
        assertBox("Review my essay.")
    }

    @Test
    fun `typing narrows the prompts, and a word nothing matches hides the heading too`() {
        show("Translate" to "Translate this.", "Daily standup" to "Write my standup.")
        type("/")
        compose.onNodeWithText("Translate").assertExists()
        compose.onNodeWithText("Daily standup").assertExists()
        type("/tra")
        compose.onNodeWithText("Translate").assertExists()
        compose.onAllNodesWithText("Daily standup").assertCountEquals(0)
        type("/rev")
        compose.onNodeWithText("/review").assertExists()
        compose.onAllNodesWithText("Saved prompts").assertCountEquals(0)
    }

    @Test
    fun `picking a prompt replaces the search and sends nothing until Send`() {
        show("Tidy" to "Use web_search, then the release skill.")
        type("/ti")
        tap(compose.onNodeWithText("Tidy"))
        // Names of Locus's tools and skills are only words here.
        assertBox("Use web_search, then the release skill.")
        tap(compose.onNodeWithContentDescription("Send"))
        assertEquals(listOf("Use web_search, then the release skill."), sent)
    }

    @Test
    fun `a prompt's blanks are asked for and filled in`() {
        show("Translate" to "Translate into {{field:Language|Spanish}}: hello")
        type("/tra")
        tap(compose.onNodeWithText("Translate"))
        compose.onNode(hasSetTextAction() and hasText("Spanish")).performTextReplacement("French")
        compose.waitForIdle()
        tap(compose.onNodeWithText("Insert"))
        assertBox("Translate into French: hello")
    }

    @Test
    fun `words that reach the box while the form is open stay after the prompt`() {
        show("Translate" to "Translate into {{field:Language|Spanish}}.")
        type("/tra")
        tap(compose.onNodeWithText("Translate"))
        compose.onNode(hasSetTextAction() and hasText("/tra")).performTextReplacement("/tra the menu")
        compose.waitForIdle()
        tap(compose.onNodeWithText("Insert"))
        assertBox("Translate into Spanish.\n\nthe menu")
    }

    @Test
    fun `from the + sheet, text already typed stays after the prompt`() {
        show("Tidy" to "Tidy this up.")
        type("the login page")
        openMore()
        tap(compose.onNodeWithText("Insert a prompt"))
        tap(compose.onNodeWithText("Tidy"))
        assertBox("Tidy this up.\n\nthe login page")
    }

    @Test
    fun `with no saved prompts a bare slash offers to make one, after the agent's commands`() {
        show()
        type("/")
        compose.onNodeWithText("/review").assertExists()
        tap(compose.onNodeWithText("Saved prompts"))
        compose.onNodeWithText("No saved prompts yet").assertExists()
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `an agent without commands still offers the prompts, also while it works`() {
        show("Tidy" to "Tidy this up.", state = ready.copy(commands = emptyList(), phase = ExternalPhase.Working(0)))
        type("/ti")
        tap(compose.onNodeWithText("Tidy"))
        assertBox("Tidy this up.")
    }
}
