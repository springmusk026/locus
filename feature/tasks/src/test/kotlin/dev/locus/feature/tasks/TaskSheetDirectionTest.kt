package dev.locus.feature.tasks

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.testing.FakeCalendarReader
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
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
import org.robolectric.annotation.GraphicsMode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import kotlin.test.assertEquals

/** What is typed in the task editor reads in its own direction. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h640dp")
class TaskSheetDirectionTest {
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
    fun `a task written in Arabic reads from the right in an English app, name and prompt`() {
        val g = TestGraph(scope)
        val vm = main.own(TasksViewModel(g.tasks, g.settingsRepository, g.secretResolver, FakeCalendarReader(), g.reminders, g.io))
        val draft = TaskDraft(title = "أخبار الصباح (باختصار).", prompt = "لخّص أخبار اليوم.\nKeep it short.", intervalMinutes = 1_440)
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { TaskSheet(draft, null, vm, onDismiss = {}, onSave = {}) } }
        }
        compose.waitForIdle()
        assertEquals(ResolvedTextDirection.Rtl, laidOut(draft.title).getParagraphDirection(0))
        val prompt = laidOut(draft.prompt)
        assertEquals(ResolvedTextDirection.Rtl, prompt.getParagraphDirection(0))
        assertEquals(ResolvedTextDirection.Ltr, prompt.getParagraphDirection(draft.prompt.lastIndex))
    }

    private fun laidOut(text: String): TextLayoutResult {
        val out = mutableListOf<TextLayoutResult>()
        compose.onNode(hasSetTextAction() and hasText(text)).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(out)
        return out.single()
    }
}
