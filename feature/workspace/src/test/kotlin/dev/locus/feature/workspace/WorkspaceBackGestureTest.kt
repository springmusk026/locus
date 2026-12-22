package dev.locus.feature.workspace

import android.content.ComponentName
import android.content.Context
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.feature.workspace.linux.LinuxViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The back gesture between the Workspace's pages (docs/design/design-system.md, "Page motion"): inside a
 * folder it peeks at the parent's listing, cancelling stays in the folder, letting go goes up without
 * leaving the screen; a file opened from elsewhere leaves back to the app.
 */
@RunWith(RobolectricTestRunner::class)
// Tall, so the top's file rows under Linux's card are laid out (a lazy list composes only what fits).
@Config(sdk = [36], qualifiers = "w360dp-h3000dp-mdpi")
class WorkspaceBackGestureTest {

    @get:Rule val compose = createEmptyComposeRule()

    @get:Rule val main = MainDispatcherRule()

    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
        scope.cancel()
    }

    /** File reads run in place, as in WorkspaceScreenshots. */
    private fun graph(): TestGraph = TestGraph(scope, dispatcher = Dispatchers.Unconfined).also { g ->
        g.workspace.resolve("notes/plan.md").apply { parentFile?.mkdirs() }.writeText("# Plan")
        g.workspace.resolve("top.txt").writeText("top")
    }

    private fun show(g: TestGraph, vm: WorkspaceViewModel, openPath: String? = null, onBack: () -> Unit = {}) {
        val linux = main.own(LinuxViewModel(g.linuxSetup, g.linux, g.settingsRepository, g.io) {})
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    WithViewModels(linux) { Settled { WorkspaceRoute(onBack = onBack, onOpenHealth = {}, openPath = openPath, viewModel = vm) } }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun back(step: (OnBackPressedDispatcher) -> Unit) {
        scenario!!.onActivity { step(it.onBackPressedDispatcher) }
        compose.waitForIdle()
    }

    private fun backIsTheScreens(): Boolean {
        var enabled = false
        scenario!!.onActivity { enabled = it.onBackPressedDispatcher.hasEnabledCallbacks() }
        return enabled
    }

    private fun event(progress: Float) = BackEventCompat(0f, 0f, progress, BackEventCompat.EDGE_LEFT)

    @Test
    fun `in a folder the gesture peeks at the parent, a cancel stays and letting go goes up`() {
        val g = graph()
        val vm = main.own(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))
        var left = 0
        show(g, vm) { left++ }
        compose.waitUntil(10_000) { !vm.uiState.value.loading && shows("top.txt") }
        assertFalse(backIsTheScreens(), "at the top, back is the app's")

        scenario!!.onActivity { vm.open(vm.uiState.value.entries.first { it.name == "notes" }) }
        compose.waitUntil(10_000) { vm.uiState.value.folder == "notes" && !vm.uiState.value.loading && shows("plan.md") && !shows("top.txt") }
        assertTrue(backIsTheScreens())

        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.5f)) }
        assertTrue(shows("top.txt"), "the parent's listing peeks in")
        assertTrue(shows("plan.md"))
        back { it.dispatchOnBackCancelled() }
        assertEquals("notes", vm.uiState.value.folder, "cancelled: still in the folder")
        assertTrue(shows("plan.md"))
        assertFalse(shows("top.txt"))

        back { it.dispatchOnBackStarted(event(0f)) }
        back { it.dispatchOnBackProgressed(event(0.5f)) }
        back { it.onBackPressed() }
        assertEquals(".", vm.uiState.value.folder)
        compose.waitUntil(10_000) { shows("top.txt") && !shows("plan.md") }
        assertEquals(0, left, "up, not out of the screen")
        assertFalse(backIsTheScreens())
    }

    @Test
    fun `a file opened from elsewhere leaves back to the app`() {
        val g = graph()
        val vm = main.own(WorkspaceViewModel(g.workspaceRepository, g.workspace, g.io))
        show(g, vm, openPath = "notes/plan.md")
        compose.waitUntil(10_000) { vm.uiState.value.openFile?.path == "notes/plan.md" && vm.uiState.value.opening == null }
        compose.waitForIdle()
        assertFalse(backIsTheScreens(), "Nav3's predictive pop takes the gesture")
    }
}
