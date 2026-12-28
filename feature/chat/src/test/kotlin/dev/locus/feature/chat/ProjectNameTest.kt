package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertNotNull

/** A project's screen says its name to TalkBack once the projects are read, not a stand-in first (docs/design/design-system.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ProjectNameTest {

    @get:Rule val compose = createEmptyComposeRule()

    /** Nothing in the view model runs until the test says so. */
    @get:Rule val main = MainDispatcherRule(StandardTestDispatcher())

    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun closeHost() {
        scenario?.close()
        scope.cancel()
    }

    @Test
    fun `a project's screen says its name once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val graph = TestGraph(scope)
        val project = assertNotNull(runBlocking { graph.projects.create("Garden") })
        val vm = main.own(ProjectsViewModel(graph.projects, graph.conversations, graph.settingsRepository))
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { ProjectRoute(project.id, onBack = {}, onOpenChat = {}, onEdit = {}, viewModel = vm) } }
        }
        compose.waitForIdle()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.PaneTitle)).assertDoesNotExist()
        compose.waitUntil(10_000) {
            main.dispatcher.scheduler.advanceUntilIdle()
            vm.rows.value != null
        }
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Garden")).assertExists()
    }
}
