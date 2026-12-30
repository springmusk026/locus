package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.model.ReceiptApprovals
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.ReceiptTokens
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.Verification
import dev.locus.core.screenshot.OnScreen
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import dev.locus.core.screenshot.Variant
import org.junit.Test
import org.robolectric.annotation.Config

/** How a run went, in each of its states (docs/design/task-receipt.md, "What it shows"). */
class RunResultScreenshots : ScreenshotTest() {

    private fun check(kind: Verification.Kind, passed: Boolean?, outdated: List<String> = emptyList(), tests: Int? = null) =
        ReceiptCheck("a1", "c-${kind.name}", kind, passed, outdatedBy = outdated, outdatedCount = outdated.size, tests = tests)

    private fun receipt(outcome: TaskOutcome, vararg checks: ReceiptCheck, files: Int = 3, detail: String? = null) = TaskReceipt(
        taskId = "t", conversationId = "c", outcome = outcome, detail = detail, startedAt = Fx.T0, endedAt = Fx.T0 + 312_000, steps = 6,
        models = emptyList(), tokens = ReceiptTokens(), cost = null, files = files, changeTurns = listOf("a1"), checks = checks.toList(),
        approvals = ReceiptApprovals(), outsideContent = emptyList(), taintedFromStart = false, helpers = emptyList(), afterMessageId = "a1",
    )

    @Composable
    private fun Result(receipt: TaskReceipt, files: List<TrackedChange> = emptyList(), current: Boolean = true) {
        val item = ChatItem.Receipt("receipt:${receipt.outcome}", receipt, files = files, current = current)
        val changes = files.takeIf { it.isNotEmpty() }?.let { ChatItem.Changes("a1:changes", "a1", it, result = item) }
        RunResultItem(item, ReceiptActions(), settled = true, changes, ChangeActions())
    }

    private val tests = Verification.Kind.TEST
    private val some = Fx.changes.take(2)

    @Test
    fun checked() = snap("result-checked", heightDp = 1500, variants = Variant.look) {
        OnScreen {
            Result(receipt(TaskOutcome.DONE, check(tests, true), check(Verification.Kind.BUILD, true)), some)
            Result(receipt(TaskOutcome.DONE, check(tests, false, tests = 2)), some)
            Result(receipt(TaskOutcome.DONE, check(tests, true, outdated = listOf("src/a.kt"))), some)
            Result(receipt(TaskOutcome.DONE, check(tests, null)), some)
            Result(receipt(TaskOutcome.DONE, check(tests, true), files = 0))
        }
    }

    @Test
    fun ended() = snap("result-ended", heightDp = 1400, variants = Variant.look) {
        OnScreen {
            Result(receipt(TaskOutcome.DONE), some)
            Result(receipt(TaskOutcome.STOPPED, check(tests, true)), some)
            Result(receipt(TaskOutcome.FAILED, detail = "Anthropic returned HTTP 529: Overloaded"), some)
            Result(receipt(TaskOutcome.DONE, check(tests, false), files = 0))
            Result(receipt(TaskOutcome.DONE, check(tests, true)), some, current = false)
        }
    }

    @Test
    fun largeFont() = snap("result-font200", heightDp = 1900, variants = listOf(Variant.Font200)) {
        OnScreen {
            RunResultItem(null, ReceiptActions(), settled = false, ChatItem.Changes("a1:changes", "a1", some), ChangeActions())
            Result(receipt(TaskOutcome.DONE, check(tests, false, tests = 2)), some)
        }
    }

    @Test
    fun undone() = snap("result-undone", heightDp = 1100, variants = Variant.look) {
        OnScreen {
            Result(receipt(TaskOutcome.DONE, check(tests, true)), Fx.changes.map { it.copy(undone = true) })
            Result(receipt(TaskOutcome.DONE, check(tests, true)), Fx.changes.mapIndexed { i, c -> c.copy(undone = i == 0) })
            Result(receipt(TaskOutcome.DONE), some.take(1))
        }
    }

    @Test
    @Config(qualifiers = "+ar")
    fun arabic() = snap("result-ar", heightDp = 900, variants = Variant.look) {
        OnScreen {
            Result(receipt(TaskOutcome.DONE, check(tests, true)), Fx.changes)
            Result(receipt(TaskOutcome.DONE, check(tests, false, tests = 2)), some)
        }
    }

    @Test
    fun review() = snapAfter("result-review", listOf(Step.Tap("Review changes")), heightDp = 900, variants = Variant.look) {
        OnScreen { Result(receipt(TaskOutcome.DONE, check(tests, true)), Fx.changes) }
    }

    @Test
    fun undoAsks() = snapAfter("result-undo-all", listOf(Step.Tap("Undo all")), heightDp = 800, variants = Variant.look) {
        OnScreen { Result(receipt(TaskOutcome.DONE, check(tests, true)), Fx.changes) }
    }
}
