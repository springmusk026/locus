package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.ChatMode
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ReviewerMode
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

/** A tool's permission, or the chat's mode, changed between the moment a call was let through and the moment it runs. */
class PolicyChangedMidCallTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)

    private class Scripted(turns: List<AssistantTurn>) : ChatModel {
        private val queue = ArrayDeque(turns)
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow { emit(ChatEvent.Completed(queue.removeFirst())) }
    }

    private class Store : TranscriptStore {
        val audit = mutableListOf<AuditEntry>()
        override suspend fun append(message: Message) = Unit
        override suspend fun record(entry: AuditEntry) { audit += entry }
    }

    private class Probe(name: String, override val risk: ToolRisk, private val onConfirm: () -> Unit = {}, private val onRun: () -> Unit = {}) : Tool {
        var runs = 0
        override val spec = ToolSpec(name, name, ObjectSchema().build())
        override fun describe(args: JsonObject) = spec.name
        override suspend fun mustConfirm(args: JsonObject): String? = null.also { onConfirm() }
        override suspend fun execute(args: JsonObject) = ToolResult("ok").also { runs++; onRun() }
    }

    private fun calls(vararg names: String) =
        AssistantTurn("", names.map { Part.ToolCall("k-$it-${names.size}", it, "{}") }, StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null)

    private val done = AssistantTurn("ok", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null)

    private suspend fun run(tools: List<Tool>, policy: () -> ToolPolicy, gate: ApprovalGate, config: AgentConfig = AgentConfig(), vararg turns: AssistantTurn): Store {
        val store = Store()
        var n = 0
        AgentLoop(Scripted(turns.toList() + done), ToolRegistry(tools), { policy() }, gate, store, config, ids = { "id${n++}" }).run(conversation, listOf(user)).toList()
        return store
    }

    private fun Store.decisions() = audit.map { it.decision }

    @Test
    fun `a call the user allowed is held to what was set while its card waited`() = runTest {
        var policy = ToolPolicy.ASK
        val write = Probe("write_file", ToolRisk.WRITE)
        val denied = run(listOf(write), { policy }, { policy = ToolPolicy.DENY; true }, turns = arrayOf(calls("write_file")))
        assertEquals(listOf(ApprovalDecision.POLICY_DENIED), denied.decisions())

        var mode = ChatMode.FULL
        val limits = AgentConfig(restrict = { tool, args -> ChatPolicy.modeDenial(mode, tool, args) })
        val readOnly = run(listOf(write), { ToolPolicy.ASK }, { mode = ChatMode.READ_ONLY; true }, limits, calls("write_file"))
        assertEquals(listOf(ApprovalDecision.POLICY_DENIED), readOnly.decisions())
        assertEquals(0, write.runs)
    }

    @Test
    fun `a call the reviewer cleared is held to what was set while it looked`() = runTest {
        var policy = ToolPolicy.ALLOW
        val write = Probe("write_file", ToolRisk.WRITE)
        val reviewer = object : ToolReviewer {
            override suspend fun review(ctx: ReviewContext): ReviewVerdict {
                policy = ToolPolicy.DENY
                return ReviewVerdict(Verdict.ALLOW, "fine", "reviewer")
            }
        }
        val config = AgentConfig(reviewer = ReviewerSetup(reviewer, ReviewerMode.REVIEW_ALL_BUT_READS, allowOutward = true, trustedMessages = listOf("go")))
        val store = run(listOf(write), { policy }, { true }, config, calls("write_file"))
        assertEquals(listOf(ApprovalDecision.POLICY_DENIED), store.decisions())
        assertEquals(0, write.runs)
    }

    @Test
    fun `calls already running side by side finish, and the next call asks`() = runTest {
        var policy = ToolPolicy.ALLOW
        val asked = mutableListOf<String>()
        // Set to Ask once the last call has joined the batch: a call's own confirmation is looked at after its policy.
        val first = Probe("read_file", ToolRisk.READ)
        val second = Probe("search_files", ToolRisk.READ, onConfirm = { policy = ToolPolicy.ASK })
        val store = run(listOf(first, second), { policy }, { asked += it.toolName; true }, turns = arrayOf(calls("read_file", "search_files"), calls("read_file")))
        assertEquals(listOf("read_file"), asked)
        assertEquals(listOf(ApprovalDecision.AUTO_ALLOWED, ApprovalDecision.AUTO_ALLOWED, ApprovalDecision.USER_APPROVED), store.decisions())
    }

    @Test
    fun `a call of a batch that hasn't begun is stopped by Deny`() = runTest {
        var policy = ToolPolicy.ALLOW
        val first = Probe("read_file", ToolRisk.READ)
        val second = Probe("search_files", ToolRisk.READ, onConfirm = { policy = ToolPolicy.DENY })
        val store = run(listOf(first, second), { policy }, { true }, turns = arrayOf(calls("read_file", "search_files")))
        assertEquals(listOf(ApprovalDecision.POLICY_DENIED, ApprovalDecision.POLICY_DENIED), store.decisions())
        assertEquals(0, first.runs + second.runs)
    }
}
