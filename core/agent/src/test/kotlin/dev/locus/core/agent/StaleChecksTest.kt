package dev.locus.core.agent

import dev.locus.core.agent.workflow.WorkflowChecks
import dev.locus.core.agent.workflow.WorkflowDraft
import dev.locus.core.agent.workflow.WorkflowPlan
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.ReceiptCheck
import dev.locus.core.model.Role
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.TaskReceipt
import dev.locus.core.model.TaskRecord
import dev.locus.core.model.Verification
import dev.locus.core.model.WorkflowCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * When a passing test, build or check run is out of date ([StaleChecks]), through the receipt that shows it
 * ([TaskReceipts.build]), the workflow check and the workflow draft. Each case is a task as it would be stored: the
 * user's message, replies with their calls, the results, and the tracked changes those calls (or helpers) made.
 */
class StaleChecksTest {
    private val t0 = 1_000_000L
    private var clock = t0
    private var n = 0
    private val messages = mutableListOf(Message("u", "c", Role.USER, listOf(Part.Text("fix the checkout bug")), t0))
    private val changes = mutableListOf<CodeChange>()

    private data class Call(val id: String, val name: String, val args: String, val result: String, val took: Long = 1_000) {
        /** When its reply was stored; set by [step]. */
        var at = 0L
    }

    private fun call(name: String, args: String, result: String, took: Long = 1_000) = Call("call${n++}", name, args, result, took)

    /** A run_command that exits [exit] after [seconds], in [cwd] when given. */
    private fun command(cmd: String, exit: Int = 0, seconds: Int = 30, cwd: String? = null): Call {
        val args = if (cwd == null) """{"command":"$cmd"}""" else """{"command":"$cmd","cwd":"$cwd"}"""
        return call("run_command", args, "Exit code $exit ($seconds.0 s).\nok", took = seconds * 1_000L)
    }

    private fun tests(exit: Int = 0, cwd: String? = null) = command("npm test", exit, cwd = cwd)
    private fun edit(path: String) = call("edit_file", """{"path":"$path"}""", "Edited $path.")

    /** One reply making [calls], then one tool message with their results once the slowest is done. */
    private fun step(vararg calls: Call): List<Call> {
        val at = (clock + 1_000).also { clock = it }
        calls.forEach { it.at = at }
        messages += Message("a${n++}", "c", Role.ASSISTANT, calls.map { Part.ToolCall(it.id, it.name, it.args) }, at)
        clock = at + calls.maxOf { it.took }
        messages += Message("r${n++}", "c", Role.TOOL, calls.map { Part.ToolResult(it.id, it.name, it.result, isError = !it.result.startsWith("Exit code 0") && it.name == "run_command") }, clock)
        return calls.toList()
    }

    private fun run(c: Call) = step(c).single()

    /** The change [c] made to [path] (workspace-relative), tracked as it would be. */
    private fun tracked(c: Call, path: String, sha: String? = null, tool: String = c.name) {
        changes += CodeChange(path, c.at + 1, c.id, tool, afterSha256 = sha)
    }

    /** A change by someone other than the chat's own calls (a helper's call [callId]) at [at]. */
    private fun helper(path: String, at: Long, callId: String = "helper-call-1") {
        changes += CodeChange(path, at, callId, "edit_file")
    }

    private fun receipt(scope: StaleChecks.Scope = StaleChecks.Scope(), audit: List<AuditEntry> = emptyList()): TaskReceipt =
        TaskReceipts.build(
            listOf(TaskRecord("t", "c", t0, clock + 60_000, TaskOutcome.DONE)), messages, audit,
            changeLog = mapOf(messages[1].id to changes.toList()), stale = scope,
        ).single()

    private fun TaskReceipt.check(kind: Verification.Kind): ReceiptCheck = checks.last { it.kind == kind }
    private val TaskReceipt.tests get() = check(Verification.Kind.TEST)

    @Test
    fun `tests that passed, then an edit, are out of date`() {
        run(tests())
        tracked(run(edit("src/checkout.ts")), "src/checkout.ts")
        val r = receipt()
        assertEquals(listOf("src/checkout.ts"), r.tests.outdatedBy)
        assertFalse(r.tests.confirmed)
        assertEquals("tests passed, then files changed", TaskReceipts.checksLabel(r))
        assertEquals("1 out of date", TaskReceipts.checksDetail(r))
        assertEquals(listOf("Changed after the tests: src/checkout.ts"), StaleText.lines(r))
    }

    @Test
    fun `an edit before the passing run, or a run again after it, leaves it passed`() {
        tracked(run(edit("src/checkout.ts")), "src/checkout.ts")
        run(tests())
        assertTrue(receipt().tests.confirmed)

        tracked(run(edit("src/cart.ts")), "src/cart.ts")
        run(tests())
        val r = receipt()
        assertTrue(r.checks.all { it.confirmed })
        assertEquals("tests passed", TaskReceipts.checksLabel(r))
        assertEquals("2 passed", TaskReceipts.checksDetail(r))
    }

    @Test
    fun `in one reply, the call order decides, not the clock`() {
        val (test, after) = step(tests(), edit("src/a.ts"))
        tracked(after, "src/a.ts")
        assertEquals(test.at, after.at)
        assertEquals(listOf("src/a.ts"), receipt().tests.outdatedBy)

        changes.clear()
        val (before, _) = step(edit("src/b.ts"), tests())
        tracked(before, "src/b.ts")
        assertTrue(receipt().tests.confirmed)
    }

    @Test
    fun `a helper's edit counts when it came after the run started, during it included`() {
        val test = run(tests())
        helper("src/during.ts", test.at + 10_000)
        assertEquals(listOf("src/during.ts"), receipt().tests.outdatedBy)

        changes.clear()
        helper("src/after.ts", clock + 5_000)
        assertEquals(listOf("src/after.ts"), receipt().tests.outdatedBy)

        changes.clear()
        helper("src/before.ts", test.at - 500)
        assertTrue(receipt().tests.confirmed)
    }

    @Test
    fun `the run's start is its audit entry's when there is one`() {
        val test = run(tests())
        helper("src/a.ts", test.at + 10_000)
        // The tests really started later than the status line's duration says (an approval was waited for).
        val audit = AuditEntry("x", "c", test.id, "run_command", "{}", ApprovalDecision.USER_APPROVED, "", false, test.at + 20_000, clock)
        assertTrue(receipt(audit = listOf(audit)).tests.confirmed)
        assertFalse(receipt().tests.confirmed)
    }

    @Test
    fun `outside the project, or another top-level folder, doesn't count`() {
        run(tests())
        tracked(run(edit("../other")), "projects/other/src/a.ts")
        val project = StaleChecks.Scope(projectFolder = "projects/app")
        assertTrue(receipt(project).tests.confirmed)
        tracked(run(edit("src/a.ts")), "projects/app/src/a.ts")
        // Named as the project's chat names it.
        assertEquals(listOf("src/a.ts"), receipt(project).tests.outdatedBy)
    }

    @Test
    fun `outside projects, a run covers the folder it ran in`() {
        run(tests(cwd = "/workspace/web"))
        tracked(run(edit("api/server.py")), "api/server.py")
        tracked(run(edit("folders/Phone/notes.ts")), "folders/Phone/notes.ts")
        assertTrue(receipt().tests.confirmed)
        tracked(run(edit("web/src/app.ts")), "web/src/app.ts")
        assertEquals(listOf("web/src/app.ts"), receipt().tests.outdatedBy)

        // `cd web && npm test` is the same; a run at the root covers every folder but connected ones.
        assertEquals("web", CommandSteps.folder(null, "cd web && npm test"))
        assertEquals("web", CommandSteps.folder("/workspace", "cd /workspace/web/src && npm test"))
        assertNull(CommandSteps.folder("/workspace", "npm test"))
        assertTrue(ChangePaths.matters("api/server.py", null, null))
        assertFalse(ChangePaths.matters("folders/Phone/notes.ts", null, null))
    }

    @Test
    fun `quoted text of a step is read, and only a read leaves the files alone`() {
        listOf("grep -rn \"a > b; c\" src", "sed -n '1,20p' a.kt", "awk '{print \$1}' f", "npm test | grep 'x && y'", "git log --grep='a | b'", "git branch -a").forEach { assertFalse(CommandSteps.changesFiles(it), it) }
        listOf("sed 'w out' a.kt", "awk 'BEGIN{system(\"x\")}'", "find . '-delete'", "env rm a.kt", "sort -o f f", "git diff --output=f", "git diff '--output=f'", "git diff --{stat,output=f}", "find . -{print,delete}").forEach { assertTrue(CommandSteps.changesFiles(it), it) }
        listOf("git add src/{a,b}.kt", "git commit -m 'fix {a,b}'", "git show stash@{0}").forEach { assertFalse(CommandSteps.changesFiles(it), it) }
        assertTrue(CommandSteps.editsAfterCheck("npm test && env rm a.kt"))
        assertFalse(CommandSteps.editsAfterCheck("npm test && git status | sort"))
    }

    @Test
    fun `a command's tracked change after the tests counts`() {
        run(tests())
        tracked(run(command("npx prettier --write src")), "src/checkout.ts")
        assertEquals(listOf("src/checkout.ts"), receipt().tests.outdatedBy)
    }

    @Test
    fun `sed and then a build leaves the tests out of date, not the build`() {
        run(tests())
        tracked(run(command("sed -i s/a/b/ src/x.ts && npm run build")), "src/x.ts", tool = "run_command")
        val r = receipt()
        assertEquals(listOf("src/x.ts"), r.tests.outdatedBy)
        assertTrue(r.check(Verification.Kind.BUILD).confirmed)
        assertEquals("checks passed, then files changed", TaskReceipts.checksLabel(r))
        assertEquals("1 passed · 1 out of date", TaskReceipts.checksDetail(r))
    }

    @Test
    fun `what a test and build command writes is its output`() {
        run(tests())
        val both = run(command("npm test && npm run build"))
        tracked(both, "dist/app.js")
        tracked(both, "src/generated/routes.ts")
        val r = receipt()
        assertTrue(r.checks.all { it.confirmed }, r.checks.toString())
        // Anyone's command under an output folder too, but not a file tool's write there: the agent meant it.
        changes.clear()
        tracked(run(command("python gen.py")), "build/gen.ts")
        assertTrue(receipt().tests.confirmed)
        tracked(run(edit("dist/config.js")), "dist/config.js")
        assertEquals(listOf("dist/config.js"), receipt().tests.outdatedBy)
    }

    @Test
    fun `eslint --fix after the tests rewrites what they tested`() {
        run(tests())
        tracked(run(command("npx eslint --fix src")), "src/cart.ts")
        val r = receipt()
        assertEquals(listOf("src/cart.ts"), r.tests.outdatedBy)
        // Its own fixes are what it checked.
        assertTrue(r.check(Verification.Kind.CHECK).confirmed)
    }

    @Test
    fun `a linked machine's pulled files count, and there's no note about untracked commands`() {
        run(tests())
        // The remote run's sync records what it pulled back with the call's id and tool (RemoteExecution.record).
        tracked(run(command("npm run codegen")), "projects/app/src/api.ts")
        val r = receipt(StaleChecks.Scope(projectFolder = "projects/app", commandsTracked = true))
        assertEquals(listOf("src/api.ts"), r.tests.outdatedBy)
        assertFalse(r.tests.mayBeOutdated)
    }

    @Test
    fun `a research workflow's report written at the end isn't a change to the code`() {
        val plan = WorkflowPlan(
            "research", "Research", "Find out",
            checks = listOf(
                WorkflowCheck(WorkflowCheck.CheckKind.TESTS_PASS, "Tests pass"),
                WorkflowCheck(WorkflowCheck.CheckKind.RESEARCH_REPORT, "The report has sources", "findings/summary.html"),
            ),
        )
        messages[0] = Message("u", "c", Role.USER, listOf(Part.Text("Find out"), Part.Text(ModeNote.wrap(WorkflowRender.note(plan)))), t0)
        run(tests())
        tracked(run(call("write_file", """{"path":"findings/summary.html","content":"x"}""", "Wrote it.")), "findings/summary.html")
        val r = receipt()
        assertTrue(r.tests.confirmed)
        assertEquals(true, r.workflow!!.checks.first().passed)
    }

    @Test
    fun `notes and reports don't count, manifests and program input do`() {
        run(tests())
        for (doc in listOf("README.md", "docs/guide.rst", "NOTES.txt", "reports/coverage.html", "out.log")) tracked(run(edit(doc)), doc)
        assertTrue(receipt().tests.confirmed)
        for (input in listOf("requirements-dev.txt", "tests/fixtures/order.txt", "content/posts/hello.md", "package-lock.json", ".eslintrc.json", "docs/page.mdx")) {
            tracked(run(edit(input)), input)
        }
        val t = receipt().tests
        assertEquals(6, t.outdatedCount)
        assertEquals(listOf("requirements-dev.txt", "tests/fixtures/order.txt", "content/posts/hello.md", "package-lock.json", ".eslintrc.json"), t.outdatedBy)
    }

    @Test
    fun `at most five paths are kept, all of them counted, three named`() {
        run(tests())
        (1..7).forEach { tracked(run(edit("src/f$it.ts")), "src/f$it.ts") }
        val t = receipt().tests
        assertEquals(5, t.outdatedBy.size)
        assertEquals(7, t.outdatedCount)
        assertEquals("Changed after the tests: src/f1.ts, src/f2.ts, src/f3.ts and 4 more", StaleText.changedAfter(t))
    }

    @Test
    fun `an edit put back is no change`() {
        tracked(run(edit("src/a.ts")), "src/a.ts", sha = "one")
        run(tests())
        tracked(run(edit("src/a.ts")), "src/a.ts", sha = "two")
        tracked(run(edit("src/a.ts")), "src/a.ts", sha = "one")
        assertTrue(receipt().tests.confirmed)
        tracked(run(edit("src/a.ts")), "src/a.ts", sha = "three")
        assertFalse(receipt().tests.confirmed)
    }

    @Test
    fun `undoing what the tests ran on counts, undoing only later changes doesn't`() {
        val before = run(edit("src/a.ts"))
        run(tests())
        val after = run(edit("src/b.ts"))
        // The user undid src/a.ts's change (made before the tests) after them: the tested code is gone.
        changes += CodeChange("src/a.ts", before.at + 1, before.id, "edit_file", undoneAt = clock + 1_000, row = 1)
        // And src/b.ts's, made after the tests: the file is back as they tested it.
        changes += CodeChange("src/b.ts", after.at + 1, after.id, "edit_file", undoneAt = clock + 2_000, row = 2)
        assertEquals(listOf("src/a.ts"), receipt().tests.outdatedBy)

        // Undone before the tests ran: they ran on the undone state.
        changes[0] = changes[0].copy(undoneAt = before.at + 2)
        assertTrue(receipt().tests.confirmed)
    }

    @Test
    fun `a failed, timed out or unclear last run keeps its own status`() {
        run(tests(exit = 1))
        tracked(run(edit("src/a.ts")), "src/a.ts")
        val r = receipt()
        assertFalse(r.tests.outdated)
        assertEquals("tests failed", TaskReceipts.checksLabel(r))

        val piped = run(command("npm test | tail -5"))
        tracked(run(edit("src/b.ts")), "src/b.ts")
        val unclear = receipt().checks.last { it.callId == piped.id }
        assertTrue(unclear.uncertain && !unclear.outdated)
    }

    @Test
    fun `a later command whose changes Locus can't see adds a quiet line, the result stays passed`() {
        run(tests())
        val gen = run(command("python scripts/gen.py"))
        val r = receipt()
        assertTrue(r.tests.mayBeOutdated)
        assertTrue(r.tests.passed == true && !r.tests.outdated)
        assertEquals("tests passed", TaskReceipts.checksLabel(r))
        assertTrue(StaleText.MAY_HAVE_CHANGED in TaskReceipts.exportText(r))
        assertEquals(true, WorkflowChecks.evaluate(listOf(WorkflowCheck(WorkflowCheck.CheckKind.TESTS_PASS, "Tests pass")), r.checks, null, emptyList()).single().passed)

        // Where commands are tracked there's nothing to say, unless that command's snapshot was skipped.
        assertFalse(receipt(StaleChecks.Scope(projectFolder = "projects/app", commandsTracked = true)).tests.mayBeOutdated)
        assertTrue(receipt(StaleChecks.Scope(projectFolder = "projects/app", commandsTracked = true, untrackedCalls = setOf(gen.id))).tests.mayBeOutdated)
    }

    @Test
    fun `git, reads and more checks don't raise the note, ssh_exec does`() {
        run(tests())
        run(command("git add -A && git commit -m 'Fix the cart' && git push"))
        run(command("git status && ls src | head"))
        run(command("npm run lint"))
        assertFalse(receipt().tests.mayBeOutdated)
        run(call("ssh_exec", """{"host":"build","command":"make install"}""", "Exit code 0.\nok"))
        assertTrue(receipt().tests.mayBeOutdated)
    }

    @Test
    fun `a workflow's test check isn't passed once files changed after the run`() {
        run(tests())
        tracked(run(edit("src/a.ts")), "src/a.ts")
        val check = WorkflowCheck(WorkflowCheck.CheckKind.TESTS_PASS, "Tests pass")
        val result = WorkflowChecks.evaluate(listOf(check), receipt().checks, "Done.", listOf("src/a.ts")).single()
        assertNull(result.passed)
        assertEquals("The last test run passed, but files changed after it: src/a.ts", result.note)
        val note = WorkflowChecks.evaluate(listOf(check), listOf(receipt().tests.copy(outdatedBy = emptyList(), mayBeOutdated = true)), null, emptyList()).single()
        assertEquals("The last test run passed. ${StaleText.MAY_HAVE_CHANGED}", note.note)
    }

    @Test
    fun `a drafted workflow doesn't take an out-of-date pass as a success criterion`() {
        run(tests())
        run(command("npm run build"))
        tracked(run(edit("src/a.ts")), "src/a.ts")
        val r = receipt()
        val trace = WorkflowDraft.Trace.of(messages, r.checks, listOf("src/a.ts"), "c", "t")
        assertEquals(emptyList(), WorkflowDraft.checks(trace).map { it.kind })
        val fresh = WorkflowDraft.Trace.of(messages, r.checks.map { it.copy(outdatedBy = emptyList()) }, emptyList(), "c", "t")
        assertEquals(listOf(WorkflowCheck.CheckKind.TESTS_PASS, WorkflowCheck.CheckKind.BUILD_PASS), WorkflowDraft.checks(fresh).map { it.kind })
    }

    @Test
    fun `the export names what changed after the tests`() {
        run(tests())
        tracked(run(edit("src/a.ts")), "src/a.ts")
        val text = TaskReceipts.exportText(receipt())
        assertTrue("tests passed, then files changed" in text, text)
        assertTrue("- Checks: 1 out of date\n  Changed after the tests: src/a.ts" in text, text)
        assertTrue("tests passed, then files changed" in TaskReceipts.notificationLine(receipt()))
    }

    @Test
    fun `a turn with no tracked rows (pruned) counts its file tool calls from the transcript`() {
        run(tests())
        run(edit("src/a.ts"))
        val record = listOf(TaskRecord("t", "c", t0, clock + 1, TaskOutcome.DONE))
        assertEquals(listOf("src/a.ts"), TaskReceipts.build(record, messages).single().tests.outdatedBy)
        // In a project chat as the chat names it; a turn that has rows goes by its rows alone.
        val project = StaleChecks.Scope(projectFolder = "projects/app")
        assertEquals(listOf("src/a.ts"), TaskReceipts.build(record, messages, stale = project).single().tests.outdatedBy)
        val rows = mapOf(messages[1].id to listOf(CodeChange("projects/app/src/old.ts", t0, "earlier", "edit_file")))
        assertTrue(TaskReceipts.build(record, messages, changeLog = rows, stale = project).single().tests.confirmed)
    }

    @Test
    fun `a file made and removed in one turn isn't a change, a file that was there and is deleted is`() {
        run(tests())
        run(call("write_file", """{"path":"scratch.py","content":"x"}""", "Wrote scratch.py."))
        run(call("copy_path", """{"from":"a.py","to":"copy.py"}""", "Copied."))
        run(call("delete_path", """{"path":"scratch.py"}""", "Deleted."))
        run(call("delete_path", """{"path":"copy.py"}""", "Deleted."))
        val record = listOf(TaskRecord("t", "c", t0, clock + 1, TaskOutcome.DONE))
        assertTrue(TaskReceipts.build(record, messages).single().tests.confirmed)
        run(edit("old.py"))
        run(call("delete_path", """{"path":"old.py"}""", "Deleted."))
        assertEquals(listOf("old.py"), TaskReceipts.build(listOf(TaskRecord("t", "c", t0, clock + 1, TaskOutcome.DONE)), messages).single().tests.outdatedBy)
    }

    @Test
    fun `a run in a connected folder covers that folder, in a project chat too`() {
        run(tests(cwd = "/workspace/folders/Phone"))
        tracked(run(edit("src/b.ts")), "projects/app/src/b.ts")
        val project = StaleChecks.Scope(projectFolder = "projects/app")
        assertTrue(receipt(project).tests.confirmed)
        tracked(run(edit("folders/Phone/a.ts")), "folders/Phone/a.ts")
        assertEquals(listOf("folders/Phone/a.ts"), receipt(project).tests.outdatedBy)
    }

    @Test
    fun `with call ids that repeat, a tracked change is ordered by time`() {
        // Chats saved before ids were unique have `call_1` in every step (ToolPairs).
        run(tests().copy(id = "call_1"))
        tracked(run(edit("src/a.ts").copy(id = "call_1")), "src/a.ts")
        assertEquals(listOf("src/a.ts"), receipt().tests.outdatedBy)
    }

    @Test
    fun `with call ids that repeat, a run starts from the result after its own reply`() {
        run(call("read_file", """{"path":"src/a.ts"}""", "text").copy(id = "call_1"))
        val test = run(tests().copy(id = "call_1"))
        // Before the tests started, after the earlier result with the same id less the run's 30 s.
        helper("src/a.ts", test.at - 500)
        assertTrue(receipt().tests.confirmed)
    }

    @Test
    fun `only this chat's audit entry within the task gives the run's start`() {
        val test = run(tests())
        helper("src/a.ts", test.at + 10_000)
        val helperChat = AuditEntry("x", "helper-chat", test.id, "run_command", "{}", ApprovalDecision.AUTO_ALLOWED, "", false, test.at + 20_000, clock)
        assertFalse(receipt(audit = listOf(helperChat)).tests.confirmed)
        val afterTask = AuditEntry("y", "c", test.id, "run_command", "{}", ApprovalDecision.AUTO_ALLOWED, "", false, clock + 100_000, clock + 100_001)
        assertFalse(receipt(audit = listOf(afterTask)).tests.confirmed)
    }

    @Test
    fun `a formatter task in a check command rewrites source`() {
        run(tests())
        tracked(run(command("./gradlew spotlessApply build")), "src/a.kt")
        assertEquals(listOf("src/a.kt"), receipt().tests.outdatedBy)
        for (fixing in listOf("./gradlew spotlessApply build", "./gradlew :app:ktlintFormat test", "mvn spotless:apply verify", "make fmt test", "npm run format")) {
            assertFalse(CommandSteps.allChecks(fixing), fixing)
        }
        for (checking in listOf("./gradlew spotlessCheck test", "make fmt --check test", "npm test && npm run build", "./gradlew test")) {
            assertTrue(CommandSteps.allChecks(checking), checking)
        }
    }

    @Test
    fun `when the project can't be read nothing is claimed`() {
        run(tests())
        tracked(run(edit("src/a.ts")), "src/a.ts")
        run(command("python gen.py"))
        val t = receipt(StaleChecks.Scope(known = false)).tests
        assertTrue(t.confirmed && !t.mayBeOutdated)
    }

    @Test
    fun `an undo after the task ended doesn't change its receipt, one during it does`() {
        val before = run(edit("src/a.ts"))
        run(tests())
        changes += CodeChange("src/a.ts", before.at + 1, before.id, "edit_file", undoneAt = clock + 120_000, row = 1)
        assertTrue(receipt().tests.confirmed)
        changes[0] = changes[0].copy(undoneAt = clock + 30_000)
        assertEquals(listOf("src/a.ts"), receipt().tests.outdatedBy)
    }

    /** The receipts of two tasks in one turn: the second goes on after [cut] with no message from the user. */
    private fun twoTasks(cut: Long, rows: Boolean = true): List<TaskReceipt> = TaskReceipts.build(
        listOf(TaskRecord("t1", "c", t0, cut, TaskOutcome.DONE), TaskRecord("t2", "c", cut + 1, clock + 1, TaskOutcome.DONE)), messages,
        changeLog = if (rows) mapOf(messages[1].id to changes.toList()) else emptyMap(), stale = StaleChecks.Scope(projectFolder = "app", commandsTracked = true),
    )

    @Test
    fun `a task that goes on in the middle of a turn reads that turn's changes`() {
        tracked(run(edit("src/a.ts")), "app/src/a.ts")
        val cut = clock
        run(tests())
        tracked(run(command("sed -i s/a/b/ src/checkout.ts")), "app/src/checkout.ts")
        assertEquals(listOf("src/checkout.ts"), twoTasks(cut).last().tests.outdatedBy)
    }

    @Test
    fun `what the next task changes in the same turn isn't this task's`() {
        run(tests())
        val cut = clock
        tracked(run(edit("src/b.ts")), "app/src/b.ts")
        run(tests())
        assertTrue(twoTasks(cut).all { it.tests.confirmed })
        assertTrue(twoTasks(cut, rows = false).all { it.tests.confirmed })
    }

    @Test
    fun `an edit after a background summary is counted once, by its tracked row`() {
        run(tests())
        run(edit("src/before.ts"))
        val kept = messages[3].id
        clock += 1_000
        messages += Message("sum", "c", Role.USER, listOf(Part.Checkpoint("so far", replacedMessages = 3, coversUpTo = messages[2].id)), clock)
        val c = run(edit("src/a.ts"))
        // The run names the turn after the first message the summary kept; the edit was undone during the task.
        val undone = CodeChange("src/a.ts", c.at + 1, c.id, "edit_file", undoneAt = c.at + 2, row = 1)
        val rows = mapOf(messages[1].id to listOf(CodeChange("src/x.ts", t0, "earlier", "edit_file")), kept to listOf(undone))
        assertTrue(TaskReceipts.build(listOf(TaskRecord("t", "c", t0, clock + 1, TaskOutcome.DONE)), messages, changeLog = rows).single().tests.confirmed)
    }

    @Test
    fun `replacing a file and then deleting it is a change, and a picked test's name isn't a formatter`() {
        run(tests())
        run(call("write_file", """{"path":"old.py","content":"x"}""", "Replaced old.py (1 byte)."))
        run(call("delete_path", """{"path":"old.py"}""", "Deleted."))
        assertEquals(listOf("old.py"), TaskReceipts.build(listOf(TaskRecord("t", "c", t0, clock + 1, TaskOutcome.DONE)), messages).single().tests.outdatedBy)
        listOf("go test -run TestFormat ./...", "cargo test format", "./gradlew test --tests DateFormat").forEach { assertTrue(CommandSteps.allChecks(it), it) }
        assertFalse(CommandSteps.allChecks("make fmt test"))
    }
}
