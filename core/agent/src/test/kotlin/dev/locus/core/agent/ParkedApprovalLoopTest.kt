package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalDecision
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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Parked approvals in the loop (docs/design/approvals-waiting.md, "Parked approvals"): a gate that stops waiting
 * parks the run with nothing of the step stored, and the user's later answer resumes it from exactly there: the
 * parked call runs once (or, denied, never), the calls after it run as they would have, and the step's results are
 * stored together before the model is asked again.
 */
class ParkedApprovalLoopTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("tidy the notes")), 0)

    private class Model(vararg turns: AssistantTurn) : ChatModel {
        val queue = ArrayDeque(turns.toList())
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request
            emit(ChatEvent.Completed(queue.removeFirst()))
        }
    }

    /** Records each run; [confirm] makes every call need a confirmation (a reason to ask the card didn't show). */
    private class Recording(val name: String, override val risk: ToolRisk, var confirm: String? = null) : Tool {
        val runs = mutableListOf<String>()
        override val spec = ToolSpec(name, "test", ObjectSchema().string("path", "p").build())
        override fun describe(args: JsonObject) = "$name ${args.str("path")}"
        var machine: CallMachine? = null
        override suspend fun mustConfirm(args: JsonObject): String? = confirm
        override suspend fun runsOn(args: JsonObject): CallMachine? = machine
        override suspend fun execute(args: JsonObject): ToolResult {
            runs += args.str("path").orEmpty()
            return ToolResult("${spec.name} ${args.str("path")} ok")
        }
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        val audit = mutableListOf<AuditEntry>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) { audit += entry }
    }

    /** Parks every card it's shown, recording them. */
    private class Parking : ApprovalGate {
        val asked = mutableListOf<ApprovalRequest>()
        override suspend fun request(request: ApprovalRequest): Boolean {
            asked += request
            throw ApprovalParked(request)
        }
    }

    /** Answers every card with [allow], recording them. */
    private class Answering(private val allow: Boolean) : ApprovalGate {
        val asked = mutableListOf<ApprovalRequest>()
        override suspend fun request(request: ApprovalRequest): Boolean {
            asked += request
            return allow
        }
    }

    private val read = Recording("read_note", ToolRisk.READ)
    private val write = Recording("write_note", ToolRisk.WRITE)
    private val delete = Recording("delete_note", ToolRisk.WRITE)

    private fun calls(vararg c: Pair<String, String>) = AssistantTurn(
        "", c.map { (id, name) -> Part.ToolCall(id, name, """{"path":"$id.md"}""") }, StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null,
    )

    private val done = AssistantTurn("Tidied.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null)

    private var n = 0
    private fun loop(model: ChatModel, gate: ApprovalGate, store: Store, policy: (Tool) -> ToolPolicy = { if (it.risk == ToolRisk.READ) ToolPolicy.ALLOW else ToolPolicy.ASK }) =
        AgentLoop(model, ToolRegistry(listOf(read, write, delete)), policy, gate, store, AgentConfig(), ids = { "id${n++}" })

    /** The run parks on b's write: a's read ran, b and c didn't. Returns the step and the transcript as stored. */
    private suspend fun parked(): Pair<ParkedStep, List<Message>> {
        val store = Store()
        val gate = Parking()
        val events = loop(Model(calls("a" to "read_note", "b" to "write_note", "c" to "delete_note")), gate, store).run(conversation, listOf(user)).toList()
        val outcome = assertIs<Outcome.Parked>(assertIs<AgentEvent.Finished>(events.last()).outcome)
        return outcome.step to listOf(user) + store.messages
    }

    @Test
    fun `a call nobody answers parks the run with nothing of the step stored`() = runTest {
        val (step, history) = parked()

        assertEquals("b", step.callId)
        assertEquals("write_note", step.request.toolName)
        // a ran and its result waits with the step; b and c never ran.
        assertEquals(listOf("a"), step.done.map { it.callId })
        assertEquals(listOf("a.md"), read.runs)
        assertTrue(write.runs.isEmpty() && delete.runs.isEmpty())
        // The transcript ends on the assistant's calls, unanswered: exactly where the run stopped.
        assertEquals(listOf(Role.USER, Role.ASSISTANT), history.map { it.role })
        assertEquals(step.assistantId, history.last().id)
        assertTrue(ParkedApprovals.stillParked(step, history))
    }

    @Test
    fun `approving later runs the parked call once and the step goes on from there`() = runTest {
        val (step, history) = parked()
        val store = Store()
        val gate = Answering(allow = true)
        val model = Model(done)

        val events = loop(model, gate, store).run(conversation, history, ParkedAnswer(step, ApprovalReply(ApprovalAnswer.ALLOW))).toList()

        assertEquals(Outcome.Completed, assertIs<AgentEvent.Finished>(events.last()).outcome)
        assertEquals(listOf("b.md"), write.runs)
        assertEquals(listOf("a.md"), read.runs, "a isn't run again")
        // b's card isn't shown again; c asks as it would have.
        assertEquals(listOf("c"), gate.asked.map { it.callId })
        assertEquals(listOf("c.md"), delete.runs)
        // One result message, in call order, right after the assistant's calls, then the reply.
        assertEquals(listOf(Role.TOOL, Role.ASSISTANT), store.messages.map { it.role })
        assertEquals(listOf("a", "b", "c"), store.messages.first().toolResults.map { it.callId })
        assertTrue(store.messages.first().toolResults.getValue("b").content.startsWith("write_note b.md ok"))
        assertEquals(ApprovalDecision.USER_APPROVED, store.audit.first { it.callId == "b" }.decision)
        // The model's next request is the transcript as it was, plus the results: the prefix is unchanged.
        assertEquals(history.map { it.id }, model.requests.single().messages.map { it.id }.take(history.size))
    }

    @Test
    fun `denying later runs nothing, even if the tool is allowed by now`() = runTest {
        val (step, history) = parked()
        val store = Store()
        val gate = Answering(allow = true)

        loop(Model(done), gate, store, policy = { ToolPolicy.ALLOW }).run(conversation, history, ParkedAnswer(step, ApprovalReply(ApprovalAnswer.DENY))).toList()

        assertTrue(write.runs.isEmpty())
        val b = store.messages.first().toolResults.getValue("b")
        assertEquals(DenyReason.DECLINED, b.content)
        assertTrue(b.isError)
        assertEquals(ApprovalDecision.USER_DENIED, store.audit.first { it.callId == "b" }.decision)
        // c still runs (it's allowed now): the step goes on as it would have after a denial.
        assertEquals(listOf("c.md"), delete.runs)
    }

    @Test
    fun `approving later holds for the card's machine, even if the tool is allowed by now`() = runTest {
        val pi = CallMachine.Remote("h", "pi", "/srv/app")
        write.machine = CallMachine.Phone
        val (step, history) = parked()
        suspend fun resumed(on: CallMachine) = Store().also { store ->
            write.machine = on
            loop(Model(done), Answering(allow = true), store, policy = { ToolPolicy.ALLOW }).run(conversation, history, ParkedAnswer(step, ApprovalReply(ApprovalAnswer.ALLOW))).toList()
        }.messages.first().toolResults.getValue("b")

        assertTrue(resumed(on = pi).isError)
        assertTrue(write.runs.isEmpty())
        assertTrue(!resumed(on = CallMachine.Phone).isError)
        assertEquals(listOf("b.md"), write.runs)
    }

    @Test
    fun `a denial with a reason reaches the model in the parked call's result`() = runTest {
        val (step, history) = parked()
        val store = Store()

        loop(Model(done), Answering(allow = false), store).run(conversation, history, ParkedAnswer(step, ApprovalReply(ApprovalAnswer.DENY, "Put it in drafts instead"))).toList()

        assertTrue(write.runs.isEmpty())
        assertTrue("Put it in drafts instead" in store.messages.first().toolResults.getValue("b").content)
    }

    @Test
    fun `a card that now asks for more than the one answered doesn't run, and isn't asked again under the same id`() = runTest {
        val (step, history) = parked()
        // Since the user answered, the call needs a confirmation the card they saw didn't ask for.
        write.confirm = "It overwrites a file."
        val gate = Answering(allow = true)
        val store = Store()

        loop(Model(done), gate, store).run(conversation, history, ParkedAnswer(step, ApprovalReply(ApprovalAnswer.ALLOW))).toList()

        // An old notification or Telegram button for "b" can't answer a new card for "b": the model is told to call again.
        assertEquals(listOf("c"), gate.asked.map { it.callId })
        assertEquals(ParkedApprovals.ASKS_MORE, store.messages.first().toolResults.getValue("b").content)
        assertTrue(write.runs.isEmpty())
        assertEquals(listOf("c.md"), delete.runs)
    }

    @Test
    fun `a resumed step can park again, keeping every result so far`() = runTest {
        val (step, history) = parked()
        val store = Store()

        val events = loop(Model(done), Parking(), store).run(conversation, history, ParkedAnswer(step, ApprovalReply(ApprovalAnswer.ALLOW))).toList()

        val again = assertIs<Outcome.Parked>(assertIs<AgentEvent.Finished>(events.last()).outcome).step
        assertEquals("c", again.callId)
        assertEquals(listOf("a", "b"), again.done.map { it.callId })
        assertEquals(listOf("b.md"), write.runs)
        assertTrue(store.messages.none { it.role == Role.TOOL }, "still nothing stored")
    }

    @Test
    fun `a resume whose message is gone fails without running anything`() = runTest {
        val (step, history) = parked()
        val moved = history + Message("u2", "c", Role.USER, listOf(Part.Text("never mind")), 1)

        val events = loop(Model(done), Answering(allow = true), Store()).run(conversation, moved, ParkedAnswer(step, ApprovalReply(ApprovalAnswer.ALLOW))).toList()

        assertIs<Outcome.Failed>(assertIs<AgentEvent.Finished>(events.last()).outcome)
        assertTrue(write.runs.isEmpty())
    }

    @Test
    fun `dismissing or expiring closes the step without running it`() = runTest {
        val (step, history) = parked()

        val closing = ParkedApprovals.closing(step, history, ParkedApprovals.EXPIRED, "t1", 5)!!

        assertEquals(Role.TOOL, closing.role)
        assertEquals(listOf("a", "b", "c"), closing.toolResults.map { it.callId })
        assertEquals("read_note a.md ok", closing.toolResults[0].content.lineSequence().first())
        assertEquals(ParkedApprovals.EXPIRED, closing.toolResults[1].content)
        assertEquals(ParkedApprovals.NOT_REACHED, closing.toolResults[2].content)
        assertTrue(write.runs.isEmpty() && delete.runs.isEmpty())
        // Once answered, there's nothing left to close.
        assertNull(ParkedApprovals.closing(step, history + closing, ParkedApprovals.DISMISSED, "t2", 6))
    }

    @Test
    fun `a stored answer stands only for the same call asking no more`() {
        val parked = ApprovalRequest("c", "b", "write_note", ToolRisk.WRITE, "write", """{"path":"b.md"}""", flags = emptySet())
        val allow = ApprovalReply(ApprovalAnswer.ALLOW)
        assertEquals(allow, ParkedApprovals.replyFor(parked, parked, allow))
        assertNull(ParkedApprovals.replyFor(parked, parked.copy(argumentsJson = """{"path":"c.md"}"""), allow))
        assertNull(ParkedApprovals.replyFor(parked, parked.copy(flags = setOf(ApprovalFlag.MUST_CONFIRM)), allow))
        assertNull(ParkedApprovals.replyFor(parked, parked.copy(flags = null), allow))
        assertNull(ParkedApprovals.replyFor(parked, parked.copy(reviewerNote = "Risky"), allow))
        assertNull(ParkedApprovals.replyFor(parked, parked, ApprovalReply(ApprovalAnswer.DENY)))
        // "Always" without the same offer now is a plain Allow: nothing is remembered that the card didn't offer.
        assertEquals(allow, ParkedApprovals.replyFor(parked, parked, ApprovalReply(ApprovalAnswer.ALLOW_ALWAYS)))
        // Fewer reasons to ask than the card had is fine.
        val flagged = parked.copy(flags = setOf(ApprovalFlag.TAINTED))
        assertEquals(allow, ParkedApprovals.replyFor(flagged, parked, allow))
    }

    @Test
    fun `a stored answer stands only for the machine the card named`() {
        fun on(place: CallPlace?) = ApprovalRequest("c", "b", "run_command", ToolRisk.EXECUTE, "Run: ls", """{"command":"ls"}""", flags = emptySet(), place = place)
        val phone = on(CallPlace("app", CallMachine.Phone))
        val box = on(CallPlace("app", CallMachine.Remote("h", "pi", "/srv/app")))
        val allow = ApprovalReply(ApprovalAnswer.ALLOW)
        assertEquals(allow, ParkedApprovals.replyFor(phone, phone, allow))
        assertNull(ParkedApprovals.replyFor(phone, box, allow))
        assertNull(ParkedApprovals.replyFor(box, phone, allow))
        assertNull(ParkedApprovals.replyFor(phone, on(CallPlace("app", null)), allow))
        // Kept from before cards said where: it named none.
        assertEquals(allow, ParkedApprovals.replyFor(on(null), box, allow))
    }

    private fun List<Part.ToolResult>.getValue(id: String) = first { it.callId == id }
}
