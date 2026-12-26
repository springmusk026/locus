package dev.locus.feature.library

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.MemoryAuthor
import dev.locus.core.agent.home.MemorySuggest
import dev.locus.core.agent.home.MemoryTidy
import dev.locus.core.data.repository.LearningRepository
import dev.locus.core.designsystem.LocusFeedbackHost
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.ProvideLocusFeedback
import dev.locus.core.designsystem.rememberLocusFeedbackState
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ChatImportSource
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** Tidy up and Suggest on screen: what TalkBack hears of a ticked proposal, and the result when the last note goes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class MemoryTidyUiTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val compose = createEmptyComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun tearDown() {
        scenario?.close()
        scope.cancel()
    }

    private fun show(content: @Composable () -> Unit) {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false, content = content) } }
        compose.waitForIdle()
    }

    private fun proposal(id: String, name: String) =
        MemoryTidy.Proposal.Delete(id, MemoryTidy.Entry("n$id", null, null, AgentHome.MemoryTopic(name, name, name, 0L), truncated = false), "old")

    @Test
    fun `a proposal's row is one checkbox that says whether it is ticked`() {
        show { TidyReview(TidyUiState.Review(listOf(proposal("p1", "coffee"), proposal("p2", "trip")), accepted = setOf("p1"), read = 2), onToggle = {}) }
        val checkbox = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox)
        compose.onNode(isToggleable() and hasText("coffee", substring = true)).assert(checkbox).assertIsOn()
        compose.onNode(isToggleable() and hasText("trip", substring = true)).assert(checkbox).assertIsOff()
    }

    @Test
    fun `forgetting the last note says so on the empty screen`() {
        val g = TestGraph(scope, AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false))
        g.home.saveMemory("coffee", "Flat white", "Flat white with oat milk.", by = MemoryAuthor.AGENT)
        val id = MemoryTidy.snapshot(listOf(MemoryTidy.Group(null, null, g.home.memoryTopics()))).entries.single().id
        g.script(ScriptedProvider.text("""{"changes":[{"action":"delete","id":"$id","reason":"old"}]}"""))
        val tidy = main.own(MemoryTidyViewModel(g.memoryTidy))
        tidy.start()
        val review = runBlocking { withTimeout(WAIT_MILLIS) { tidy.state.first { it is TidyUiState.Review } } } as TidyUiState.Review
        tidy.toggle(review.proposals.single().id)
        // The list has already switched to the empty one by the time the result arrives.
        tidy.apply()
        runBlocking { withTimeout(WAIT_MILLIS) { tidy.applied.first { it != null } } }
        val about = main.own(AboutYouViewModel(LearningRepository(g.home, g.settingsRepository, g.library, g.secrets, g.database.conversationDao, g.database.projectDao, g.io)))
        val suggest = main.own(MemorySuggestViewModel(g.memorySuggest))
        val library = main.own(LibraryViewModel(g.library))
        show {
            val feedback = rememberLocusFeedbackState()
            ProvideLocusFeedback(feedback) {
                WithViewModels(tidy, about, suggest) { LibraryRoute(onBack = {}, viewModel = library) }
                LocusFeedbackHost(feedback)
            }
        }
        waitFor(context.getString(R.string.library_memory_empty_title))
        waitFor(context.resources.getQuantityString(R.plurals.library_tidy_applied, 1, 1))
    }

    @Test
    fun `after an import Suggest opens once, not again at each return to Memory`() {
        val g = TestGraph(scope, AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false))
        runBlocking { g.importChat(ChatImportSource.CHATGPT, "a", "Moving to Lisbon", listOf("I'm moving to Lisbon in March.", "Congratulations!"), updatedAt = System.currentTimeMillis()) }
        val tidy = main.own(MemoryTidyViewModel(g.memoryTidy))
        val about = main.own(AboutYouViewModel(LearningRepository(g.home, g.settingsRepository, g.library, g.secrets, g.database.conversationDao, g.database.projectDao, g.io)))
        val suggest = main.own(MemorySuggestViewModel(g.memorySuggest))
        val library = main.own(LibraryViewModel(g.library))
        show { WithViewModels(tidy, about, suggest) { LibraryRoute(onBack = {}, suggestMemories = true, viewModel = library) } }
        compose.waitUntil(WAIT_MILLIS) { suggest.state.value != SuggestUiState.Closed }
        suggest.cancel()
        compose.waitForIdle()
        compose.onNodeWithText(context.getString(R.string.library_tab_helpers)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(context.getString(R.string.library_tab_memory)).performClick()
        waitFor(context.getString(R.string.library_suggest_title))
        compose.waitForIdle()
        assertEquals(SuggestUiState.Closed, suggest.state.value)
    }

    @Test
    fun `a failed save is said above the list and read out, in both sheets`() {
        val proposals = (1..30).map { proposal("p$it", "note-$it") }
        val review = TidyUiState.Review(proposals, accepted = setOf("p30"), read = 30, saveFailed = true)
        val sheet = mutableIntStateOf(0)
        show {
            if (sheet.intValue == 0) {
                MemoryTidySheet(review, onToggle = {}, onApply = {}, onRetry = {}, onDismiss = {})
            } else {
                MemorySuggestSheet(SuggestUiState.Review(review, MemorySuggest.Plan(emptyList(), 0, 0, 0, 0)), {}, {}, {}, {}, {}, {})
            }
        }
        repeat(2) {
            sheet.intValue = it
            compose.waitForIdle()
            compose.onNodeWithText("note 30", substring = true).performScrollTo()
            compose.onNodeWithText(context.getString(R.string.library_tidy_save_failed_body), substring = true)
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        }
    }

    private fun waitFor(text: String) = compose.waitUntil(WAIT_MILLIS) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}
