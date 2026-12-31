package dev.locus.feature.chat

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.TrackedChange
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.ReceiptApprovals
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.ReceiptCost
import dev.locus.core.model.ReceiptTokens
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.Verification
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a run's result says and in which tone, for every way a run can end (docs/design/task-receipt.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RunResultTest {
    private val test = ReceiptCheck("m", "c1", Verification.Kind.TEST, true)
    private val build = ReceiptCheck("m", "c2", Verification.Kind.BUILD, true)
    private val receipt = TaskReceipt(
        taskId = "t", conversationId = "c", outcome = TaskOutcome.DONE, detail = null, startedAt = 0, endedAt = 312_000, steps = 6,
        models = emptyList(), tokens = ReceiptTokens(), cost = null, files = 3, changeTurns = listOf("m"), checks = listOf(test),
        approvals = ReceiptApprovals(), outsideContent = emptyList(), taintedFromStart = false, helpers = emptyList(), afterMessageId = "m",
    )

    private fun file(n: Int, path: String = "src/f$n.ts", undone: Boolean = false) =
        TrackedChange(n.toLong(), "m", path, TrackedChange.Kind.MODIFIED, 2, 1, null, binary = false, isDirectory = false, undone = undone, canUndo = true)

    private val files = (1..3).map { file(it) }

    /** A check as a receipt has it, from what its command printed. */
    private fun ran(command: String, exit: Int, output: String, id: String = "c1"): ReceiptCheck {
        val o = Verification.ofRunCommand("""{"command":"$command"}""", "Exit code $exit (13.0 s)\n$output", isError = exit != 0)!!
        return ReceiptCheck("m", id, o.command.kind, o.passed, uncertain = o.verdict == Verification.Verdict.UNCERTAIN, tests = o.tests, scope = Verification.scope(command))
    }

    private fun result(r: TaskReceipt, changed: List<TrackedChange> = files, resources: Resources = testResources) =
        runResult(resources, ChatItem.Receipt("receipt:t", r, files = changed))

    private fun result(item: ChatItem.Receipt) = runResult(testResources, item)

    private fun assertReads(title: String, detail: String, tone: Tone, result: RunResult) = assertEquals(Triple(title, detail, tone), Triple(result.title, result.detail, result.tone))

    @Test
    fun `tests that passed are the title, with how many when the runner said`() {
        assertReads("44 tests passed", "Done in 5m 12s · 3 files changed", Tone.Live, result(receipt.copy(checks = listOf(ran("npm test", 0, "Tests:       44 passed, 44 total")))))
        assertReads("Tests passed", "Done in 5m 12s · 3 files changed", Tone.Live, result(receipt))
        assertReads("Tests passed", "Done in 5m 12s · 3 files changed · build passed", Tone.Live, result(receipt.copy(checks = listOf(build, test))))
        assertReads("Tests passed", "Done in 5m 12s", Tone.Live, result(receipt.copy(files = 0), changed = emptyList()))
    }

    @Test
    fun `a check that didn't end in a pass is never green, and the worst one is the title`() {
        val failed = receipt.copy(checks = listOf(build, test.copy(passed = false)))
        assertReads("Tests failed", "Done in 5m 12s · 3 files changed · build passed", Tone.Critical, result(failed))
        assertReads("2 tests failed", "Done in 5m 12s · 3 files changed", Tone.Critical, result(receipt.copy(checks = listOf(ran("npm test", 1, "Tests:       2 failed, 42 passed, 44 total")))))
        assertReads("Tests timed out", "Done in 5m 12s · 3 files changed", Tone.Caution, result(receipt.copy(checks = listOf(test.copy(passed = null)))))
        assertReads("Tests passed, then files changed", "Done in 5m 12s · 3 files changed", Tone.Caution, result(receipt.copy(checks = listOf(test.copy(outdatedBy = listOf("src/f1.ts"), outdatedCount = 1)))))
        assertReads("Tests finished", "Done in 5m 12s · 3 files changed", Tone.Caution, result(receipt.copy(checks = listOf(test.copy(uncertain = true)))))
        // A later command may have changed files where Locus doesn't see it: the details say so, and it isn't green.
        assertReads("Tests passed", "Done in 5m 12s · 3 files changed", Tone.Neutral, result(receipt.copy(checks = listOf(test.copy(mayBeOutdated = true)))))
    }

    @Test
    fun `a failure that was fixed and run again is a pass, but not one that only a narrower run follows`() {
        val before = ran("npm test", 1, "Tests:       3 failed, 41 passed, 44 total", id = "c0")
        fun after(later: ReceiptCheck) = receipt.copy(checks = listOf(before, later))
        val fixed = after(ran("npm test", 0, "Tests:       44 passed, 44 total"))
        assertReads("44 tests passed", "Done in 5m 12s · 3 files changed", Tone.Live, result(fixed))
        // Its details, Home and the export read the same receipt.
        assertTrue("tests passed" in receiptSummary(testResources, fixed) && "failed" !in receiptSummary(testResources, fixed))
        assertNull(receiptChecksTone(fixed))
        assertReads("Tests finished", "Done in 5m 12s · 3 files changed", Tone.Caution, result(after(ran("npm test -- src/f1.test.ts", 0, "Tests:       3 passed, 3 total"))))
        // The same tests on another machine say nothing about these.
        assertEquals(Tone.Caution, result(after(ran("npm test", 0, "Tests:       44 passed, 44 total").copy(place = "build-server:/workspace"))).tone)
        // Without what the runs ran on, nothing says the second one covered the first.
        assertEquals(Tone.Caution, result(after(test)).tone)
    }

    @Test
    fun `changed code that nothing tested says so, notes and a coding agent's turn don't`() {
        val untested = receipt.copy(checks = emptyList())
        assertReads("3 files changed", "Done in 5m 12s · no tests run", Tone.Neutral, result(untested))
        assertReads("3 files changed", "Done in 5m 12s", Tone.Neutral, result(untested.copy(checksUnknown = true)))
        assertReads("1 file changed", "Done in 5m 12s", Tone.Live, result(untested.copy(files = 1), changed = listOf(file(1, "notes.md"))))
        val turn = turnResult(testResources, TaskOutcome.DONE, "Done", 252_000, "$0.04", files)
        assertReads("3 files changed", "Done in 4m 12s · $0.04", Tone.Neutral, turn)
    }

    @Test
    fun `a run that didn't finish says that first, whatever its tests did`() {
        assertReads("Stopped by you", "5m 12s · 3 files changed · tests passed", Tone.Neutral, result(receipt.copy(outcome = TaskOutcome.STOPPED)))
        assertReads("Failed", "5m 12s · 3 files changed · tests passed", Tone.Critical, result(receipt.copy(outcome = TaskOutcome.FAILED, detail = "HTTP 529")))
        val turn = turnResult(testResources, TaskOutcome.STOPPED, "Stopped by you", null, null, files)
        assertReads("Stopped by you", "3 files changed", Tone.Neutral, turn)
    }

    @Test
    fun `the colour fills the latest result, but never that of a run an error ended`() {
        assertTrue(fillsResult(TaskOutcome.DONE, current = true, settled = true))
        assertFalse(fillsResult(TaskOutcome.DONE, current = false, settled = true))
        assertFalse(fillsResult(TaskOutcome.DONE, current = true, settled = false))
        assertFalse(fillsResult(TaskOutcome.FAILED, current = true, settled = true))
    }

    @Test
    fun `after an undo the result says what is left, and has no colour`() {
        val all = result(receipt.copy(files = 0), changed = files.map { it.copy(undone = true) })
        assertReads("Undid the changes to 3 files", "Done in 5m 12s · tests passed before the undo", Tone.Neutral, all)
        val some = result(receipt.copy(files = 2), changed = listOf(file(1, undone = true)) + files.drop(1))
        assertReads("1 of 3 files undone", "Done in 5m 12s · tests passed before the undo", Tone.Neutral, some)
    }

    @Test
    fun `the cost is in the result, so the reply under it needn't say it`() {
        assertEquals("Done in 5m 12s · 3 files changed · ≈$0.04", result(receipt.copy(tokens = ReceiptTokens(requests = 1), cost = ReceiptCost(0.042, partial = false))).detail)
    }

    @Test
    fun `it reads in the user's language`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val spanish = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag("es")) }).resources
        assertEquals("44 pruebas superadas", result(receipt.copy(checks = listOf(ran("npm test", 0, "Tests:       44 passed, 44 total"))), resources = spanish).title)
    }

    @Test
    fun `only the last run of a turn is its result, and only the chat's latest may take a colour`() {
        val parked = receipt.copy(taskId = "p", outcome = TaskOutcome.PARKED)
        val shown = turnReceipts(listOf(parked, receipt), hasReply = true, hasFiles = true) { files }
        assertEquals("receipt:t", shown.onCard?.key)
        assertEquals(listOf(false), shown.earlier.map { it.asResult || it.attached })
        assertTrue(shown.resultBelow)
        assertTrue(shown.last.single().attached)
        // The run before it tested these files: the last one doesn't say that nobody did, nor that all is well.
        val untested = receipt.copy(checks = emptyList())
        fun reads(vararg before: TaskReceipt) = result(turnReceipts(before.toList() + untested, hasReply = true, hasFiles = true) { files }.onCard!!)
        assertReads("3 files changed", "Done in 5m 12s", Tone.Neutral, reads(parked))
        assertReads("3 files changed", "Done in 5m 12s", Tone.Neutral, reads(untested.copy(taskId = "p", checksUnknown = true)))
        assertReads("3 files changed", "Done in 5m 12s · no tests run", Tone.Neutral, reads(untested.copy(taskId = "p")))
        // A plain answer: no result, one quiet fact beside the reply.
        val answer = turnReceipts(listOf(receipt.copy(files = 0, checks = emptyList())), hasReply = true, hasFiles = false) { emptyList() }
        assertFalse(answer.resultBelow || answer.last.single().asResult)
        assertTrue(answer.last.single().attached)

        val items = listOf(ChatItem.Changes("m:changes", "m", files, result = shown.onCard), ChatItem.User("u2", "Now the docs"), ChatItem.Receipt("receipt:2", receipt)).markEarlierResults()
        assertEquals(false, (items[0] as ChatItem.Changes).result?.current)
        assertEquals(true, (items[2] as ChatItem.Receipt).current)
    }
}
