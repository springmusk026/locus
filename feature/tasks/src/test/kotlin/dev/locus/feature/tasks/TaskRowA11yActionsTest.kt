package dev.locus.feature.tasks

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.outbox.DeliveryState
import dev.locus.core.data.outbox.DeliveryStatus
import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerSource
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** TalkBack's Actions menu on a collapsed task row: the buttons that otherwise wait behind the expand. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class TaskRowA11yActionsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val calls = mutableListOf<String>()

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private val handlers = TaskRowActions(
        onOpenChat = { calls += "open:$it" },
        onHistory = { calls += "history" },
        onTest = { calls += "test" },
        onRunNow = { calls += "run" },
        onEdit = { calls += "edit" },
        onDuplicate = { calls += "duplicate" },
        onDelete = { calls += "delete" },
        onRetryDelivery = { calls += "retry" },
    )

    private fun show(item: TaskItem) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) { Row(item) }
            }
        }
        compose.waitForIdle()
    }

    @Composable
    private fun Row(item: TaskItem) {
        val actions = taskRowCustomActions(item, handlers)
        ListRow(title = item.task.title, modifier = Modifier.semantics { customActions = actions }, onClick = {})
    }

    private fun actions() = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        .fetchSemanticsNode().config[SemanticsActions.CustomActions]

    private fun task(lastChat: String? = null, trigger: TaskTrigger? = null) =
        ScheduledTask("t", "Weather", "p", 1_440, enabled = true, lastRunAt = null, lastSummary = null, lastConversationId = lastChat, trigger = trigger)

    @Test
    fun `a schedule that never ran offers Run now, Edit, Duplicate and Delete`() {
        show(TaskItem(task()))
        assertEquals(listOf("Run now", "Edit", "Duplicate", "Delete"), actions().map { it.label })
    }

    @Test
    fun `a task that has run offers Open last run, and an event task History and Test event`() {
        show(TaskItem(task(lastChat = "chat-1", trigger = TaskTrigger(TriggerSource.NTFY))))
        assertEquals(listOf("Open last run", "History", "Test event", "Run now", "Edit", "Duplicate", "Delete"), actions().map { it.label })
    }

    @Test
    fun `Run now is left out while the task runs`() {
        show(TaskItem(task(), run = RunNowStatus.RUNNING))
        assertEquals(listOf("Edit", "Duplicate", "Delete"), actions().map { it.label })
    }

    @Test
    fun `invoking an action calls its handler`() {
        show(TaskItem(task(lastChat = "chat-1")))
        for (label in listOf("Open last run", "Run now", "Edit", "Duplicate", "Delete")) {
            val action = actions().first { it.label == label }
            compose.runOnUiThread { action.action() }
        }
        assertEquals(listOf("open:chat-1", "run", "edit", "duplicate", "delete"), calls)
    }

    private fun delivery(state: DeliveryState) = DeliveryStatus(state, listOf("Telegram"), nextAttemptAt = 1, lastError = "HTTP 502", attempts = 1)

    @Test
    fun `a queued or given-up delivery offers Retry delivery first, as the opened row's box shows it`() {
        for (state in listOf(DeliveryState.QUEUED, DeliveryState.GAVE_UP)) {
            show(TaskItem(task(), delivery = delivery(state)))
            assertEquals(listOf("Retry delivery", "Run now", "Edit", "Duplicate", "Delete"), actions().map { it.label }, "$state")
            scenario?.close()
        }
    }

    @Test
    fun `no Retry delivery while it sends or once delivered, where the box's button is off or gone`() {
        for (state in listOf(DeliveryState.SENDING, DeliveryState.DELIVERED)) {
            show(TaskItem(task(), delivery = delivery(state)))
            assertEquals(listOf("Run now", "Edit", "Duplicate", "Delete"), actions().map { it.label }, "$state")
            scenario?.close()
        }
    }

    @Test
    fun `Retry delivery calls the retry handler`() {
        show(TaskItem(task(), delivery = delivery(DeliveryState.GAVE_UP)))
        val action = actions().first { it.label == "Retry delivery" }
        compose.runOnUiThread { action.action() }
        assertEquals(listOf("retry"), calls)
    }
}
