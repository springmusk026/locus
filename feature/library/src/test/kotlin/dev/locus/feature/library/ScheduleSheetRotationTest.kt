package dev.locus.feature.library

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.WorkflowRepository
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.SavedWorkflow
import dev.locus.core.model.Workflow
import dev.locus.core.testing.MainDispatcherRule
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

/** How often a workflow is to run, picked and not scheduled yet, stays picked when the phone turns (docs/design/adaptive-ready-tier3.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w400dp-h1200dp-mdpi")
class ScheduleSheetRotationTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val compose = createEmptyComposeRule()

    private val scope = CoroutineScope(SupervisorJob())
    private var scenario: ActivityScenario<ComponentActivity>? = null

    @After
    fun tearDown() {
        scenario?.close()
        scope.cancel()
    }

    @Test
    fun `how often a workflow runs is kept when the phone turns, and only for that workflow`() {
        val g = TestGraph(scope)
        val vm = main.own(
            LibraryWorkflowsViewModel(WorkflowRepository(g.home, g.helper, g.conversations, g.receipts, g.changes, g.settingsRepository, g.runner, g.tasks, g.io), g.projects),
        )
        fun show(id: String) = scenario!!.onActivity {
            val sheet = LibraryWorkflowSheet.Schedule(SavedWorkflow(Workflow(id = id, name = id, goal = "Read the news")))
            it.setContent { LocusTheme(darkTheme = false) { ScheduleSheet(sheet, vm) } }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        scenario = ActivityScenario.launch(ComponentActivity::class.java)

        show("news")
        compose.onNodeWithText("Weekly").performScrollTo().assertIsNotSelected().performClick().assertIsSelected()
        scenario!!.recreate()
        show("news")
        compose.onNodeWithText("Weekly").performScrollTo().assertIsSelected()
        // Another workflow's sheet opened there instead starts at the default.
        scenario!!.recreate()
        show("mail")
        compose.onNodeWithText("Weekly").performScrollTo().assertIsNotSelected()
        compose.onNodeWithText("Daily").assertIsSelected()
    }
}
