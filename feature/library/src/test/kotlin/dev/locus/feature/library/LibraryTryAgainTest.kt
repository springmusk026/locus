package dev.locus.feature.library

import androidx.activity.compose.setContent
import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.repository.PromptRepository
import dev.locus.core.data.repository.WorkflowRepository
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.SavedPrompt
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

/** A red card on a Library page always has something to tap that helps, not only a way to close it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h1000dp-mdpi")
class LibraryTryAgainTest {

    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createEmptyComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob())
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun tearDown() {
        scenario?.close()
        scope.cancel()
    }

    private fun show(content: @Composable () -> Unit) {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity { it.setContent { LocusTheme(darkTheme = false) { content() } } }
    }

    private fun waitFor(text: String) = compose.waitUntil(WAIT_MILLIS) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun tryAgain() = compose.onNodeWithText(context.getString(R.string.library_action_try_again)).performClick()

    @Test
    fun `an import that failed can be tried again, in the form it came from`() {
        val g = TestGraph(scope)
        val vm = main.own(LibraryViewModel(g.library))
        val workflows = main.own(LibraryWorkflowsViewModel(WorkflowRepository(g.home, g.helper, g.conversations, g.receipts, g.changes, g.settingsRepository, g.runner, g.tasks, g.io), g.projects))
        vm.importSkillFromGitHub("https://github.com/northwind-labs/agent-skills/tree/main/invoice-extract")
        runBlocking { withTimeout(WAIT_MILLIS) { vm.importStatus.first { it is SkillImportStatus.Failed } } }
        show { WithViewModels(workflows) { LibraryRoute(onBack = {}, viewModel = vm, initialTab = LibraryKind.SKILLS.tab) } }
        waitFor(context.getString(R.string.library_skills_import_failed_title))
        tryAgain()
        waitFor(context.getString(R.string.library_skills_import_link_label))
    }

    @Test
    fun `a sign-in that failed can be tried again`() {
        val g = TestGraph(scope)
        val asked = AtomicInteger()
        g.http = { asked.incrementAndGet(); throw IOException("No route to host") }
        val vm = main.own(LibraryViewModel(g.library))
        vm.addMcpServer("Notes", "https://notes.example/mcp", null)
        vm.resetServiceSetup()
        runBlocking { withTimeout(WAIT_MILLIS) { vm.signInStatus.first { it is SignInStatus.Failed } } }
        val before = asked.get()
        show { LibraryRoute(onBack = {}, viewModel = vm, initialTab = LibraryKind.CONNECTORS.tab) }
        waitFor(context.getString(R.string.library_connectors_sign_in_failed_title))
        tryAgain()
        compose.waitUntil(WAIT_MILLIS) { asked.get() > before }
    }

    @Test
    fun `a prompt that couldn't be moved is moved by Try again once it can be`() {
        val home = tmp.newFolder()
        val vm = main.own(LibraryPromptsViewModel(PromptRepository(AgentHome(home), Dispatchers.Unconfined)))
        vm.save(SavedPrompt("", "Translate", "Translate this"))
        vm.save(SavedPrompt("", "Standup", "Write my standup"))
        val inTheWay = File(home, "prompts.json.tmp/x").apply { parentFile!!.mkdirs(); writeText("x") }.parentFile!!
        vm.move(vm.all.value.last(), -1)
        show { PromptsTab(vm) }
        waitFor(context.getString(R.string.library_error_save_change))
        inTheWay.deleteRecursively()
        tryAgain()
        compose.waitUntil(WAIT_MILLIS) { vm.all.value.first().name == "Standup" }
        assertEquals(null, vm.error.value)
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}
