package dev.locus.feature.tasks

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.tasks.RunNowStatus
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.model.Reminder
import dev.locus.core.model.ScheduledTask
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.TaskTrigger
import dev.locus.core.model.TriggerHealth
import dev.locus.core.model.TriggerSource
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset
import kotlin.test.assertEquals

/** [taskKeys] names what [taskSections] lays out: with one of them out of step the list would hold still by the wrong row. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h4000dp-mdpi")
class TaskListKeysTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val topic = TaskTrigger(TriggerSource.NTFY, topicUrl = "https://ntfy.sh/backups_4f9a")

    @Test
    fun `the keys the list holds still by are its items' own, in order`() {
        fun task(id: String, change: (ScheduledTask) -> ScheduledTask = { it }) = TaskItem(change(ScheduledTask(id, id, "Look.", 60, enabled = true, lastRunAt = null, lastSummary = null)))
        val groups = TaskGroups.of(
            listOf(
                task("access") { it.copy(trigger = topic, triggerHealth = TriggerHealth.NOT_SET_UP) }, task("failed") { it.copy(lastOutcome = TaskRunOutcome.FAILED, lastSummary = "Failed: x") },
                task("runs").copy(run = RunNowStatus.RUNNING), task("next"), task("waits") { it.copy(trigger = topic) }, task("off") { it.copy(enabled = false) },
            ),
        )
        val reminders = listOf(Reminder("r", "Call", 2))
        val nothing = { _: ScheduledTask -> }
        val list = TaskListActions(RunClock(1, ZoneOffset.UTC), emptyList(), nothing, {}, nothing, nothing, nothing, nothing, nothing, nothing, nothing, nothing, { _, _ -> }, nothing, { CalendarAccess(false) {} })
        lateinit var state: LazyListState
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
        val scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                state = rememberLazyListState()
                LocusTheme(darkTheme = false) {
                    LazyColumn(state = state) { taskSections(groups, list) { remindersSection(reminders, 1, ZoneOffset.UTC, exact = true, onCancel = {}) } }
                }
            }
        }
        compose.waitForIdle()
        assertEquals<List<Any>>(taskKeys(groups, reminders), state.layoutInfo.visibleItemsInfo.map { it.key })
        scenario.close()
    }
}
