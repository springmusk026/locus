package dev.locus.feature.tasks

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.datastore.SecretStore
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import dev.locus.core.testing.FakeCalendarReader
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.TestVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The task editor closes once the task is saved; until then it keeps what was typed and says why it couldn't be. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp")
class TaskSheetSaveTest {
    @get:Rule(order = 0) val main = MainDispatcherRule()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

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

    @Test
    fun `a token that can't be saved stays in the open form, and is saved once the keys open`() {
        val vault = TestVault(open = true)
        val g = TestGraph(scope, vault = vault)
        val id = runBlocking { g.tasks.create("Alerts", "Tell me.", 60, trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.example/alerts"), token = "tk_first") }
        val vm = main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
        runBlocking { withTimeout(10_000) { vm.uiState.first { it is TasksUiState.Ready } } }
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) } }
        }
        waitFor("Alerts")
        val row = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)).fetchSemanticsNode()
        compose.runOnUiThread { row.config[SemanticsActions.CustomActions].single { it.label == "Edit" }.action() }
        waitFor("Edit “Alerts”")
        val prompt = compose.onNode(hasSetTextAction() and hasText("Tell me."))
        prompt.performTextReplacement("Tell me what failed.")
        val token = context.getString(R.string.tasks_trigger_ntfy_token_saved)
        compose.onNode(hasSetTextAction() and hasText(token)).performScrollTo().performTextReplacement("tk_second")
        compose.waitForIdle()

        vault.setOpen(false)
        compose.onNodeWithText("Save").performClick()
        waitFor(LOCKED)
        compose.onNodeWithText(LOCKED).assertIsDisplayed()
        compose.onNodeWithText("Tell me what failed.").assertExists()
        assertEquals("Tell me.", runBlocking { g.tasks.get(id)!!.prompt })

        vault.setOpen(true)
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Edit “Alerts”")).fetchSemanticsNodes().isEmpty() }
        assertEquals("Tell me what failed." to "tk_second", runBlocking { g.tasks.get(id)!!.prompt to g.secrets.get(SecretStore.triggerToken(id)) })
    }

    private fun waitFor(text: String) = compose.waitUntil(10_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    private companion object {
        const val LOCKED = "Saved keys open after you unlock the phone for the first time since it restarted."
    }
}
