package dev.locus.core.agent

import dev.locus.core.agent.tools.agentControlTools
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The completion check's "files changed after the last check" by the receipt's rule ([StaleChecks]): per kind, only
 * changes that matter, and tracked changes the transcript can't show, still with one appended note per task.
 */
class CompletionCheckStaleTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val ask = Message("u", "c", Role.USER, listOf(Part.Text("fix the parser")), 0)

    private class ScriptedModel(vararg turns: AssistantTurn) : ChatModel {
        val queue = ArrayDeque(turns.toList())
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request.copy(messages = request.messages.toList())
            emit(ChatEvent.Completed(queue.removeFirst()))
        }
    }

    /** `run_command`, every run passing in a second. */
    private class FakeShell : Tool {
        override val risk = ToolRisk.WRITE
        override val spec = ToolSpec("run_command", "test", ObjectSchema().string("command", "c").build())
        override fun describe(args: JsonObject) = "run ${args.str("command")}"
        override suspend fun execute(args: JsonObject) = ToolResult("Exit code 0 (1.0 s).\nok")
    }

    private class FakeEdit : Tool {
        override val risk = ToolRisk.WRITE
        override val spec = ToolSpec("edit_file", "test", ObjectSchema().string("path", "p").build())
        override fun describe(args: JsonObject) = "edit ${args.str("path")}"
        override suspend fun execute(args: JsonObject) = ToolResult("Edited.")
    }

    private class MemoryStore : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private var n = 0
    private fun calls(vararg calls: Pair<String, String>) =
        AssistantTurn("", calls.map { (name, args) -> Part.ToolCall("call${n++}", name, args) }, StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null)

    private fun run(cmd: String) = "run_command" to """{"command":"$cmd"}"""
    private fun edit(path: String) = "edit_file" to """{"path":"$path"}"""
    private fun done(text: String = "All done.") = AssistantTurn(text, emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null)

    private var now = 1_000_000L
    private var ids = 0
    private fun loop(model: ChatModel, store: TranscriptStore, config: AgentConfig = AgentConfig(completionCheck = true)) = AgentLoop(
        model, ToolRegistry(agentControlTools() + FakeShell() + FakeEdit()), { ToolPolicy.ALLOW }, ApprovalGate { true }, store, config,
        ids = { "id${ids++}" }, clock = { now.also { now += 1_000 } },
    )

    private fun notes(store: MemoryStore) = store.messages.filter { CompletionCheck.openItemsIn(it) != null }

    /** A transcript from [steps]: each a reply with one call and its result. */
    private fun transcript(vararg steps: Pair<String, String>, results: List<String> = steps.map { if (it.first == "run_command") "Exit code 0 (1.0 s).\nok" else "Edited." }): List<Message> =
        listOf(ask) + steps.withIndex().flatMap { (i, s) ->
            listOf(
                Message("a$i", "c", Role.ASSISTANT, listOf(Part.ToolCall("k$i", s.first, s.second)), 10_000L * (i + 1)),
                Message("r$i", "c", Role.TOOL, listOf(Part.ToolResult("k$i", s.first, results[i])), 10_000L * (i + 1) + 1_000),
            )
        } + Message("end", "c", Role.ASSISTANT, listOf(Part.Text("Done.")), 999_999)

    @Test
    fun `tests, an edit, then a passing build still asks for the tests`() {
        val open = CompletionCheck.open(transcript(run("pytest"), edit("parse.py"), run("make")))
        assertEquals(listOf("parse.py"), open.unverifiedEdits)
        val note = CompletionCheck.note(open)
        assertTrue("Files changed after the last test run, not checked since: parse.py." in note, note)
        // Before, the build hid it: the last test or build came after the edit.
    }

    @Test
    fun `a lint or type check that passed in this task counts too`() {
        val open = CompletionCheck.open(transcript(run("npx tsc --noEmit"), edit("src/a.ts")))
        assertEquals(listOf("src/a.ts"), open.unverifiedEdits)
        assertTrue("after the last lint or type check" in CompletionCheck.note(open))
    }

    @Test
    fun `notes, build output and files outside the project aren't asked about`() {
        assertTrue(CompletionCheck.open(transcript(run("pytest"), edit("README.md"), edit("docs/notes.txt"))).isEmpty)
        // A helper's edit outside the project's folder doesn't count; one inside does, named as the chat names it.
        val t = transcript(run("pytest"))
        val outside = CodeChange("projects/other/a.py", 50_000, "helper-1", "edit_file")
        assertTrue(CompletionCheck.open(t, listOf(outside), "projects/app").isEmpty)
        val inside = CodeChange("projects/app/src/a.py", 50_000, "helper-1", "edit_file")
        assertEquals(listOf("src/a.py"), CompletionCheck.open(t, listOf(inside), "projects/app").unverifiedEdits)
        // A command that only builds leaves its output: not an edit.
        val build = transcript(run("pytest"), run("npm run build"))
        assertTrue(CompletionCheck.open(build, listOf(CodeChange("dist/app.js", 30_500, "k1", "run_command")), null).isEmpty)
    }

    @Test
    fun `a file made and removed in one turn isn't asked about`() {
        val made = transcript(run("pytest"), "write_file" to """{"path":"scratch.py","content":"x"}""", "delete_path" to """{"path":"scratch.py"}""")
        assertTrue(CompletionCheck.open(made).isEmpty, CompletionCheck.open(made).toString())
        // A file that was there and is deleted is a change.
        assertEquals(listOf("old.py"), CompletionCheck.open(transcript(run("pytest"), edit("old.py"), "delete_path" to """{"path":"old.py"}""")).unverifiedEdits)
    }

    @Test
    fun `a turn that has tracked rows goes by them, its transcript calls aren't added again`() {
        val t = transcript(run("pytest"), edit("parse.py"))
        // The task's turn (the first message after the user's) has a row, from before the tests ran.
        val rows = listOf(CodeChange("lexer.py", 1_000, "earlier", "edit_file", turn = "a0"))
        assertTrue(CompletionCheck.open(t, rows, null).isEmpty)
        assertEquals(listOf("parse.py"), CompletionCheck.open(t, rows.map { it.copy(turn = "elsewhere") }, null).unverifiedEdits)
    }

    @Test
    fun `a project chat's own edits are its folder's`() {
        val open = CompletionCheck.open(transcript(run("pytest"), edit("src/a.py"), edit("notes/plan.md")), null, "projects/app")
        assertEquals(listOf("src/a.py"), open.unverifiedEdits)
    }

    @Test
    fun `a helper's tracked edit after the tests gets the one note, appended, so every request's prefix holds`() = runTest {
        val asked = mutableListOf<Set<String>>()
        val config = AgentConfig(
            completionCheck = true,
            trackedChanges = { turns -> asked += turns; listOf(CodeChange("src/helper.py", Long.MAX_VALUE, "helper-call", "edit_file")) },
        )
        val model = ScriptedModel(calls(run("pytest")), done(), done("Not run since the helper's change."))
        val store = MemoryStore()
        loop(model, store, config).run(conversation, listOf(ask)).toList()

        val note = notes(store).single()
        assertTrue("src/helper.py" in note.text, note.text)
        assertTrue(asked.single().isNotEmpty() && "u" !in asked.single(), "the task's turns, not the user's message")
        val reqs = model.requests
        assertEquals(3, reqs.size)
        for (i in 1 until reqs.size) {
            assertEquals(reqs[i - 1].system, reqs[i].system)
            assertEquals(reqs[i - 1].tools, reqs[i].tools)
            assertEquals(reqs[i - 1].messages, reqs[i].messages.take(reqs[i - 1].messages.size), "request $i only appends")
        }
        assertEquals(note.id, reqs.last().messages.last().id)

        // The same task run again doesn't ask twice.
        val again = MemoryStore()
        loop(ScriptedModel(done("Still not run.")), again, config).run(conversation, listOf(ask) + store.messages).toList()
        assertTrue(notes(again).isEmpty())
    }

    @Test
    fun `a failing hook never fails the run, the transcript still counts`() = runTest {
        val config = AgentConfig(completionCheck = true, trackedChanges = { error("database gone") })
        val model = ScriptedModel(calls(run("pytest")), calls(edit("parse.py")), done(), done("parse.py isn't tested."))
        val store = MemoryStore()
        val events = loop(model, store, config).run(conversation, listOf(ask)).toList()
        assertTrue("parse.py" in notes(store).single().text)
        assertEquals(Outcome.Completed, (events.last() as AgentEvent.Finished).outcome)
    }

    @Test
    fun `a README edit after the tests isn't open, through the loop`() = runTest {
        val model = ScriptedModel(calls(run("pytest")), calls(edit("README.md")), done())
        val store = MemoryStore()
        loop(model, store).run(conversation, listOf(ask)).toList()
        assertTrue(notes(store).isEmpty())
        assertEquals(3, model.requests.size)
    }
}
