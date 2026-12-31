package dev.locus.feature.library

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.data.repository.LearningRepository
import dev.locus.core.data.repository.PromptRepository
import dev.locus.core.data.repository.WorkflowRepository
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertTrue

/**
 * Library as tools/release_screens_test.py and tools/update_test.py go through it on GitHub's emulator: the same labels,
 * found on what is on screen and tapped where they stand, in that window without its bars. tools/test_app_driver.py checks
 * that the labels are the same.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h796dp-280dpi")
class LibraryOnTheEmulatorTest {

    @get:Rule val compose = createEmptyComposeRule()

    /** Their work ends on Android's main thread, as in the app: a page never sees its state change from another one. */
    private val models = mutableListOf<ViewModel>()
    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null

    /** The kinds after Memory, in the bar's order: each one's tab, and a text no other page has. */
    private val kinds = listOf(
        "^Skills(,|$)" to "^No skills yet$",
        "^Prompts(,|$)" to "^Browse starter prompts$",
        "^Connectors(,|$)" to "^No connectors yet$",
        "^Helpers(,|$)" to "^Your helpers$",
    )

    @After
    fun tearDown() {
        scenario?.close()
        models.forEach { it.viewModelScope.cancel() }
        scope.cancel()
    }

    private fun show(content: @Composable () -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false, content = content) } }
    }

    private fun <T : ViewModel> own(model: T): T = model.also { models += it }

    private fun showLibrary(g: TestGraph) {
        val library = own(LibraryViewModel(g.library))
        val pages = listOf(
            own(AboutYouViewModel(LearningRepository(g.home, g.settingsRepository, g.library, g.secrets, g.database.conversationDao, g.database.projectDao, g.io))),
            own(MemoryTidyViewModel(g.memoryTidy)),
            own(MemorySuggestViewModel(g.memorySuggest)),
            own(LibraryWorkflowsViewModel(WorkflowRepository(g.home, g.helper, g.conversations, g.receipts, g.changes, g.settingsRepository, g.runner, g.tasks, g.io), g.projects)),
            own(LibraryPromptsViewModel(PromptRepository(g.home, g.io))),
        )
        show { WithViewModels(*pages.toTypedArray()) { LibraryRoute(onBack = {}, viewModel = library) } }
        waitFor("^About you$")
    }

    /** Where [pattern] is on screen, top first; what is scrolled away has no size. */
    private fun onScreen(pattern: String) = compose.onAllNodes(
        SemanticsMatcher("says $pattern") { node ->
            val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            texts.any(Regex(pattern)::containsMatchIn)
        },
        useUnmergedTree = true,
    ).fetchSemanticsNodes(atLeastOneRootRequired = false).map { it.boundsInRoot }.filter { !it.isEmpty }.sortedBy { it.top }

    private fun waitFor(pattern: String, scroll: Boolean = false) = try {
        compose.waitUntil(pattern, WAIT_MILLIS) {
            onScreen(pattern).isNotEmpty().also { found ->
                if (!found && scroll) compose.onNode(isRoot()).performTouchInput { swipe(Offset(centerX, height * 0.7f), Offset(centerX, height * 0.4f), durationMillis = 400) }
            }
        }
    } catch (e: ComposeTimeoutException) {
        throw AssertionError("No $pattern on screen, only: ${texts()}", e)
    }

    /** Everything the page says, for a wait that ended without what it waited for. */
    private fun texts(): List<String> = compose.onAllNodes(SemanticsMatcher("any") { true }, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false)
        .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

    private fun tap(pattern: String, scroll: Boolean = false) {
        waitFor(pattern, scroll)
        val at = onScreen(pattern).first().center
        compose.onNode(isRoot()).performTouchInput { click(at) }
        compose.waitForIdle()
    }

    @Test
    fun `every kind opens from its tab and shows a text of its own without scrolling`() {
        showLibrary(TestGraph(scope))
        val texts = listOf("^About you$") + kinds.map { it.second }
        kinds.forEach { (tab, text) ->
            tap(tab)
            waitFor(text)
            (texts - text).forEach { assertTrue(onScreen(it).isEmpty(), "$it on $tab") }
        }
    }

    @Test
    fun `a tab with something waiting is found by the same label`() {
        show { KindBar(LibraryKind.MEMORY, LibraryKind.entries.associateWith { 2 }, onSelect = {}) }
        compose.waitForIdle()
        kinds.forEach { (tab, _) -> assertTrue(onScreen(tab).isNotEmpty(), tab) }
    }

    @Test
    fun `a saved note is a row that opens to its text`() {
        val g = TestGraph(scope)
        g.home.saveMemory("harbour hours", "When the harbour opens", NOTE, by = MemoryAuthor.AGENT)
        showLibrary(g)
        assertTrue(onScreen(Regex.escape(NOTE)).isEmpty())
        tap("(?i)^harbour hours$", scroll = true)
        waitFor(Regex.escape(NOTE))
    }

    private companion object {
        const val WAIT_MILLIS = 20_000L
        const val NOTE = "The harbour opens at seven."
    }
}
