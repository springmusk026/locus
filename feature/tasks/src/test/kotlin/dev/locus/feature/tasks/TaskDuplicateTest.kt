package dev.locus.feature.tasks

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.datastore.SecretStore
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ModeNote
import dev.locus.core.model.QuietHours
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskConditions
import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import dev.locus.core.testing.FakeCalendarReader
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Duplicate (#901): a new task's sheet filled in from another task, without its history or access token, saved only on Create. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp")
class TaskDuplicateTest {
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

    private fun vm(g: TestGraph) = main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))

    private fun tasks(g: TestGraph): List<ScheduledTask> = runBlocking { g.tasks.tasks.first() }

    /** Opens Tasks and picks Duplicate on its only task. */
    private fun duplicateOnScreen(g: TestGraph) {
        val vm = vm(g)
        runBlocking { withTimeout(10_000) { vm.uiState.first { it is TasksUiState.Ready } } }
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { TasksRoute(onBack = {}, onOpenChat = {}, viewModel = vm) } }
        }
        val rows = SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions)
        compose.waitUntil(10_000) { compose.onAllNodes(rows).fetchSemanticsNodes().isNotEmpty() }
        val row = compose.onNode(rows).fetchSemanticsNode()
        compose.runOnUiThread { row.config[SemanticsActions.CustomActions].single { it.label == "Duplicate" }.action() }
        waitFor(context.getString(R.string.tasks_sheet_copied))
    }

    private fun waitFor(text: String) = compose.waitUntil(10_000) { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty() }

    private fun create(g: TestGraph): ScheduledTask {
        compose.onNodeWithText(context.getString(R.string.tasks_sheet_create)).performClick()
        compose.waitUntil(10_000) { tasks(g).size == 2 }
        return tasks(g).single { it.title.endsWith("(copy)") }
    }

    @Test
    fun `a timed task opens a filled-in sheet, saved only on Create, without its runs`() {
        val g = TestGraph(scope)
        val conditions = TaskConditions(requiresCharging = true, unmeteredOnly = true, batteryNotLow = false)
        val id = runBlocking {
            g.tasks.create("Digest", "Summarise the news", 1_440, conditions, firstRunMinuteOfDay = 450, keepRuns = 200, notify = TaskNotify.PROBLEMS)
                .also { g.tasks.recordRun(it, "chat-9", "Rain at noon.", TaskRunOutcome.DONE) }
        }
        duplicateOnScreen(g)
        // Filled in as a plain new task, not as a digest template; nothing exists yet.
        compose.onNode(isHeading() and hasText("New task")).assertExists()
        compose.onNode(hasSetTextAction() and hasText("Digest (copy)")).assertExists()
        assertEquals(listOf(id), tasks(g).map { it.id })

        val copy = create(g)
        assertEquals("Summarise the news", copy.prompt)
        assertEquals(1_440, copy.intervalMinutes)
        assertEquals(conditions, copy.conditions)
        assertEquals(200, copy.keepRuns)
        assertEquals(TaskNotify.PROBLEMS, copy.notify)
        assertEquals(450, g.tasks.dailySlot(copy.id)?.minuteOfDay)
        assertEquals(listOf(null, null, null, null), listOf(copy.lastRunAt, copy.lastConversationId, copy.lastSummary, copy.lastOutcome))
        // The original keeps its own.
        assertEquals("chat-9", tasks(g).single { it.id == id }.lastConversationId)
    }

    @Test
    fun `an event task's copy has no token until one is entered`() {
        val g = TestGraph(scope)
        val trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.example/alerts", contains = "backup", minPriority = 4, minGapMinutes = 60, quietHours = QuietHours(23 * 60, 390))
        val id = runBlocking { g.tasks.create("Alerts", "Tell me.", 60, trigger = trigger, token = "tk_first") }
        duplicateOnScreen(g)
        // The field is a new task's, and says the other one's token wasn't copied.
        compose.onNodeWithText(context.getString(R.string.tasks_trigger_ntfy_token_not_copied)).performScrollTo().assertExists()
        compose.onNodeWithText(context.getString(R.string.tasks_trigger_ntfy_token_saved)).assertDoesNotExist()

        val copy = create(g)
        assertEquals(trigger, copy.trigger)
        runBlocking {
            assertNull(g.secrets.get(SecretStore.triggerToken(copy.id)))
            assertEquals("tk_first", g.secrets.get(SecretStore.triggerToken(id)))
        }
    }

    @Test
    fun `a token entered in the copy is the copy's own`() {
        val g = TestGraph(scope)
        val id = runBlocking { g.tasks.create("Alerts", "Tell me.", 60, trigger = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.example/alerts"), token = "tk_first") }
        duplicateOnScreen(g)
        val field = context.getString(R.string.tasks_trigger_ntfy_token_optional)
        compose.onNode(hasSetTextAction() and hasText(field)).performScrollTo().performTextReplacement("tk_second")
        val copy = create(g)
        runBlocking {
            assertEquals("tk_second" to "tk_first", g.secrets.get(SecretStore.triggerToken(copy.id)) to g.secrets.get(SecretStore.triggerToken(id)))
        }
    }

    @Test
    fun `a workflow task's copy keeps the hidden plan, through the saved state too`() {
        val g = TestGraph(scope)
        val stored = "Summarise the news" + ModeNote.wrap("The user started their saved workflow “Digest”. <workflow_plan>{}</workflow_plan>")
        runBlocking { g.tasks.create("Digest", stored, 1_440) }
        val vm = vm(g)
        val draft = runBlocking { vm.duplicateOf(tasks(g).single(), "Digest (copy)") }
        assertEquals("Summarise the news", draft.prompt)
        assertFalse(assertNotNull(draft.copied).tokenLeftOut)
        val restored = TaskDraftState.fromList(TaskDraftState.toList(draft))
        assertEquals(draft, restored)
        runBlocking { vm.create(restored.copy(prompt = "Summarise tech news")).join() }
        val copy = tasks(g).single { it.title == "Digest (copy)" }
        assertEquals(stored.replace("the news", "tech news"), copy.prompt)
        assertTrue(copy.enabled)
    }
}
