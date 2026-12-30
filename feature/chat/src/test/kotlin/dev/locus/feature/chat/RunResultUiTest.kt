package dev.locus.feature.chat

import android.content.ComponentName
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.FileEdit
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.LocusTheme
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.model.ReceiptApprovals
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.ReceiptTokens
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.Verification
import kotlin.test.assertEquals
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A run's result on screen: what TalkBack hears, what its buttons do, and the one line that moves while it goes on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RunResultUiTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null

    @Before
    fun registerHost() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private fun show(content: @Composable () -> Unit) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent { LocusTheme(darkTheme = false) { Column(Modifier.verticalScroll(rememberScrollState())) { content() } } }
        }
        compose.waitForIdle()
    }

    private val files = (1..3).map { n ->
        TrackedChange(n.toLong(), "m", "src/f$n.ts", TrackedChange.Kind.MODIFIED, n, 0, "@@ -1 +1 @@\n-a\n+b", binary = false, isDirectory = false, undone = false, canUndo = true)
    }
    private val receipt = TaskReceipt(
        taskId = "t", conversationId = "c", outcome = TaskOutcome.DONE, detail = null, startedAt = 0, endedAt = 312_000, steps = 6,
        models = emptyList(), tokens = ReceiptTokens(), cost = null, files = 3, changeTurns = listOf("m"),
        checks = listOf(ReceiptCheck("m", "c1", Verification.Kind.TEST, true)),
        approvals = ReceiptApprovals(), outsideContent = emptyList(), taintedFromStart = false, helpers = emptyList(), afterMessageId = "m",
    )

    @Composable
    private fun Result(actions: ChangeActions = ChangeActions()) {
        val item = ChatItem.Receipt("receipt:t", receipt)
        RunResultItem(item, ReceiptActions(), settled = true, ChatItem.Changes("m:changes", "m", files, result = item), actions)
    }

    @Test
    fun `the result is one heading that opens the run's details`() {
        show { Result() }
        val head = compose.onNodeWithContentDescription("Task: Tests passed · Done in 5m 12s · 3 files changed")
        assertEquals(true, head.fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
        compose.onAllNodes(isHeading()).assertCountEquals(1)
        head.performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Run details").assertExists()
    }

    @Test
    fun `Review changes goes through the files one after another`() {
        show { Result() }
        compose.onNode(hasText("Review changes") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("File 1 of 3").assertExists()
        compose.onNodeWithContentDescription("Next file").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("File 2 of 3").assertExists()
        compose.onNode(hasContentDescription("More actions for f2.ts")).assertExists()
    }

    @Test
    fun `a folder is shown whole where it fits, and shortened where it doesn't`() {
        var width by mutableStateOf(Sizes.touchTarget * 6)
        show { Box(Modifier.width(width)) { RoomyOrShort(AnnotatedString("garden-app/src/checkout"), AnnotatedString("…/src/checkout"), 1) } }
        compose.onNodeWithText("garden-app/src/checkout").assertIsDisplayed()
        compose.onNodeWithText("…/src/checkout").assertIsNotDisplayed()
        width = Spacing.xs
        compose.waitForIdle()
        compose.onNodeWithText("garden-app/src/checkout").assertIsNotDisplayed()
        compose.onNodeWithText("…/src/checkout").assertIsDisplayed()
    }

    @Test
    fun `the next file starts with its edits folded`() {
        val edited = files.map { f -> f.copy(edits = listOf(FileEdit(f.path, "e${f.id}", "edit_file", 0, 1, 0, diff = "@@ -1 +1 @@\n+edit of ${f.id}"))) }
        show { ChangesCard(ChatItem.Changes("m:changes", "m", edited), ChangeActions()) }
        compose.onNode(hasText("Review changes") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Edited") and hasClickAction()).performClick()
        compose.waitForIdle()
        compose.onNode(hasText("edit of 1", substring = true)).assertExists()
        compose.onNodeWithContentDescription("Next file").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("File 2 of 3").assertExists()
        compose.onNode(hasText("edit of 2", substring = true)).assertDoesNotExist()
    }

    @Test
    fun `Undo all asks before it undoes anything`() {
        var undone: String? = null
        show { Result(ChangeActions(undoTurn = { undone = it })) }
        compose.onNode(hasText("Undo all") and hasClickAction()).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(null, undone)
        compose.onNode(hasText("Undo") and hasClickAction()).performClick()
        compose.waitForIdle()
        assertEquals("m", undone)
    }

    @Test
    fun `memory and budget show beside the title once they're nearly used up`() {
        fun budget(tokens: Long, cost: Double? = null) = dev.locus.core.agent.BudgetMeter(tokens = tokens, tokenLimit = if (cost == null) 500_000 else null, costUsd = cost, costLimit = 2.0, elapsedMs = 0, timeLimitMs = null)
        assertEquals(listOf(false, false, true, true), listOf(null, 0.79f, 0.8f, 1f).map(::nearlyFull))
        // The share is of the limit the entry's text shows.
        assertEquals(listOf(false, true), listOf(budget(182_000), budget(450_000)).map { nearlyFull(budgetFraction(it)) })
        assertEquals(true, nearlyFull(budgetFraction(budget(0, cost = 1.9))))
        show { ChatMenuItems(listOfNotNull(budgetMenuItem(budget(182_000)) {}, memoryMenuItem(0.64f, 128_000) {})) {} }
        compose.onNode(hasText("Task budget") and hasText("182k / 500k") and hasClickAction()).assertExists()
        compose.onNode(hasText("64%") and hasClickAction()).assertExists()
    }

    @Test
    fun `the live line shows the time after ten seconds, and TalkBack hears only the words`() {
        val now = System.currentTimeMillis()
        show {
            RunningLine("Running the tests", since = now - 80_000)
            RunningLine("Thinking", since = now)
        }
        val line = compose.onNodeWithContentDescription("Running the tests").fetchSemanticsNode().config
        assertEquals(listOf("Running the tests"), line[SemanticsProperties.ContentDescription])
        assertEquals(true, line[SemanticsProperties.Text].single().text.startsWith("Running the tests · 1m"))
        assertEquals("Thinking", compose.onNodeWithContentDescription("Thinking").fetchSemanticsNode().config[SemanticsProperties.Text].single().text)
    }
}
