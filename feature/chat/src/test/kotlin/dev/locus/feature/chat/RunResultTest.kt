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

    private fun ran(command: String, exit: Int, output: String, key: String = "c1"): ChatItem.Verification {
        val content = "Exit code $exit (13.0 s)\n$output"
        val outcome = Verification.ofRunCommand("""{"command":"$command"}""", content, isError = exit != 0)!!
        val result = dev.locus.core.model.Part.ToolResult(key, "run_command", content, isError = exit != 0)
        return ChatItem.Verification("m:$key", ChatItem.ToolCall("m:$key", "run_command", """{"command":"$command"}""", result), outcome)
    }

    private fun result(r: TaskReceipt, changed: List<TrackedChange> = files, runs: List<ChatItem.Verification> = emptyList(), resources: Resources = testResources) =
        runResult(resources, ChatItem.Receipt("receipt:t", r, checks = checkEnds(r, runs.associateBy { it.key })), changed)

    private fun assertReads(title: String, detail: String, tone: Tone, result: RunResult) = assertEquals(Triple(title, detail, tone), Triple(result.title, result.detail, result.tone))

    @Test
    fun `tests that passed are the title, with how many when the runner said`() {
        assertReads("44 tests passed", "Done in 5m 12s · 3 files changed", Tone.Live, result(receipt, runs = listOf(ran("npm test", 0, "Tests:       44 passed, 44 total"))))
        assertReads("Tests passed", "Done in 5m 12s · 3 files changed", Tone.Live, result(receipt))
        assertReads("Tests passed", "Done in 5m 12s · 3 files changed · build passed", Tone.Live, result(receipt.copy(checks = listOf(build, test))))
        assertReads("Tests passed", "Done in 5m 12s", Tone.Live, result(receipt.copy(files = 0), changed = emptyList()))
    }

    @Test
    fun `a check that didn't end in a pass is never green, and the worst one is the title`() {
        val failed = receipt.copy(checks = listOf(build, test.copy(passed = false)))
        assertReads("Tests failed", "Done in 5m 12s · 3 files changed · build passed", Tone.Caution, result(failed))
        assertReads("2 tests failed", "Done in 5m 12s · 3 files changed", Tone.Caution, result(receipt.copy(checks = listOf(test.copy(passed = false))), runs = listOf(ran("npm test", 1, "Tests:       2 failed, 42 passed, 44 total"))))
        assertReads("Tests timed out", "Done in 5m 12s · 3 files changed", Tone.Caution, result(receipt.copy(checks = listOf(test.copy(passed = null)))))
        assertReads("Tests passed, then files changed", "Done in 5m 12s · 3 files changed", Tone.Caution, result(receipt.copy(checks = listOf(test.copy(outdatedBy = listOf("src/f1.ts"), outdatedCount = 1)))))
        assertReads("Tests finished", "Done in 5m 12s · 3 files changed", Tone.Caution, result(receipt.copy(checks = listOf(test.copy(uncertain = true)))))
    }

    @Test
    fun `a failure that was fixed and run again is a pass, but not one that only a narrower run follows`() {
        val r = receipt.copy(checks = listOf(ReceiptCheck("m", "c0", Verification.Kind.TEST, false), test))
        val before = ran("npm test", 1, "Tests:       3 failed, 41 passed, 44 total", key = "c0")
        assertEquals("44 tests passed", result(r, runs = listOf(before, ran("npm test", 0, "Tests:       44 passed, 44 total"))).title)
        val narrower = result(r, runs = listOf(before, ran("npm test -- src/f1.test.ts", 0, "Tests:       3 passed, 3 total")))
        assertReads("Tests finished", "Done in 5m 12s · 3 files changed", Tone.Caution, narrower)
        // Without the runs' cards nothing says what the second run covered.
        assertEquals(Tone.Caution, result(r).tone)
    }

    @Test
    fun `changed code that nothing tested says so, notes and a coding agent's turn don't`() {
        val untested = receipt.copy(checks = emptyList())
        assertReads("3 files changed", "Done in 5m 12s · no tests run", Tone.Live, result(untested))
        assertReads("1 file changed", "Done in 5m 12s", Tone.Live, result(untested.copy(files = 1), changed = listOf(file(1, "notes.md"))))
        val turn = turnResult(testResources, TaskOutcome.DONE, "Done", 252_000, "$0.04", files)
        assertReads("3 files changed", "Done in 4m 12s · $0.04", Tone.Live, turn)
    }

    @Test
    fun `a run that didn't finish says that first, whatever its tests did`() {
        assertReads("Stopped by you", "5m 12s · 3 files changed · tests passed", Tone.Neutral, result(receipt.copy(outcome = TaskOutcome.STOPPED)))
        assertReads("Failed", "5m 12s · 3 files changed · tests passed", Tone.Critical, result(receipt.copy(outcome = TaskOutcome.FAILED, detail = "HTTP 529")))
        val turn = turnResult(testResources, TaskOutcome.STOPPED, "Stopped by you", null, null, files)
        assertReads("Stopped by you", "3 files changed", Tone.Neutral, turn)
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
        assertEquals("44 pruebas superadas", result(receipt, runs = listOf(ran("npm test", 0, "Tests:       44 passed, 44 total")), resources = spanish).title)
    }

    @Test
    fun `counts come from the runner's own tally`() {
        fun count(command: String, output: String) = testCount(ran(command, 0, output).outcome, CheckState.PASSED)
        assertEquals(12, count("pytest", "===== 12 passed in 0.52s ====="))
        assertEquals(44, count("npx vitest run", " Tests  44 passed (44)"))
        assertNull(count("npm test", "ok"))
    }

    @Test
    fun `only the last run of a turn is its result, and only the chat's latest may take a colour`() {
        val parked = receipt.copy(taskId = "p", outcome = TaskOutcome.PARKED)
        val shown = turnReceipts(listOf(parked, receipt), hasReply = true, hasFiles = true, emptyMap())
        assertEquals("receipt:t", shown.onCard?.key)
        assertEquals(listOf(false), shown.earlier.map { it.asResult || it.attached })
        assertTrue(shown.resultBelow)
        assertTrue(shown.last.single().attached)
        // A plain answer: no result, one quiet fact beside the reply.
        val answer = turnReceipts(listOf(receipt.copy(files = 0, checks = emptyList())), hasReply = true, hasFiles = false, emptyMap())
        assertFalse(answer.resultBelow || answer.last.single().asResult)
        assertTrue(answer.last.single().attached)

        val items = listOf(ChatItem.Changes("m:changes", "m", files, result = shown.onCard), ChatItem.User("u2", "Now the docs"), ChatItem.Receipt("receipt:2", receipt)).markEarlierResults()
        assertEquals(false, (items[0] as ChatItem.Changes).result?.current)
        assertEquals(true, (items[2] as ChatItem.Receipt).current)
    }
}
