package dev.locus.core.agent

import dev.locus.core.agent.workflow.WorkflowPlan
import dev.locus.core.agent.workflow.WorkflowScope
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.Role
import dev.locus.core.model.TodoStatus
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Auto: the agent works without calling the user, and a block never waits for anyone (docs/design/auto-mode.md). */
class AutoModeTest {
    private class FakeTool(name: String, private val confirm: String? = null, private val clearance: ReviewerClearance = ReviewerClearance.REVIEWER, private val words: Int? = null) : Tool {
        var runs = 0
        override val risk = ToolRisk.WRITE
        override val spec = ToolSpec(name, "test", ObjectSchema().string("path", "p").build())
        override fun describe(args: JsonObject) = args.str("path").let { path -> words?.let { path.orEmpty().take(it) } ?: "${spec.name} $path" }
        override suspend fun mustConfirm(args: JsonObject) = confirm
        var judgedIn: String? = null
        override suspend fun reviewText(args: JsonObject) = if (words == null) "the card's words" else describe(args)
        override suspend fun reviewerClearance(args: JsonObject) = clearance.also { judgedIn = currentCoroutineContext()[ToolCallContext]?.conversationId }
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("ok").also { runs++ }
    }

    private class Reviewer(private val answer: suspend (ReviewContext) -> ReviewVerdict?) : ToolReviewer {
        val seen = mutableListOf<ReviewContext>()
        override suspend fun review(ctx: ReviewContext) = answer(ctx.also { seen += it })
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        val decisions = mutableListOf<ApprovalDecision>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) { decisions += entry.decision }
        fun results() = messages.flatMap { it.parts }.filterIsInstance<Part.ToolResult>().map { it.content }
    }

    private class Ran(val store: Store, val asked: List<ApprovalRequest>, val events: List<AgentEvent>)

    private suspend fun run(
        tool: FakeTool,
        reviewer: ToolReviewer,
        policy: ToolPolicy = ToolPolicy.ASK,
        chosen: Boolean = false,
        readOnly: Boolean = false,
        calls: Int = 1,
        from: ReviewerSetup? = ReviewerSetup(reviewer, ReviewerMode.AUTO),
        escalate: String? = null,
        path: String? = null,
        changed: (suspend (ReviewerMode) -> ReviewerChange?)? = null,
    ): Ran {
        val store = Store()
        val asked = mutableListOf<ApprovalRequest>()
        // One call to a step, as a model that reads each result before the next.
        val turns = (1..calls).map {
            AssistantTurn("", listOf(Part.ToolCall("call$it", tool.spec.name, """{"path":"${path ?: "a$it"}"}""")), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null)
        } + AssistantTurn("Done.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null)
        val queue = ArrayDeque(turns)
        val model = object : ChatModel {
            override val format = ApiFormat.OPENAI_CHAT
            override fun stream(request: ChatRequest): Flow<ChatEvent> = flow { emit(ChatEvent.Completed(queue.removeFirst())) }
        }
        val gate = object : ApprovalGate {
            override suspend fun request(request: ApprovalRequest) = true.also { asked += request }
        }
        var id = 0
        val events = AgentLoop(
            model, ToolRegistry(listOf(tool)), { policy }, gate, store,
            AgentConfig(readOnly = readOnly, reviewer = from, reviewerChanged = changed, escalate = escalate?.let { why -> { _, _ -> why } }), ids = { "id${id++}" }, askedByChoice = { chosen },
        ).run(Conversation("c", "t", "p", "system", 0, 0), listOf(Message("u", "c", Role.USER, listOf(Part.Text("fix my site")), 0))).toList()
        return Ran(store, asked, events)
    }

    private fun says(verdict: Verdict, reason: String = "because") = Reviewer { ReviewVerdict(verdict, reason, model = "m") }

    @Test
    fun `work on the phone runs without the user or the reviewer`() = runTest {
        val reviewer = says(Verdict.DENY)
        val tool = FakeTool("write_file")
        val ran = run(tool, reviewer)
        assertEquals(1, tool.runs)
        assertTrue(ran.asked.isEmpty() && reviewer.seen.isEmpty())
        assertEquals(listOf(ApprovalDecision.AUTO_ALLOWED), ran.store.decisions)
    }

    @Test
    fun `a call is judged in its own chat, by the words the user would read`() = runTest {
        for (policy in listOf(ToolPolicy.ASK, ToolPolicy.ALLOW)) {
            val reviewer = says(Verdict.ALLOW)
            val tool = FakeTool("browser_click", confirm = "The button says “Go”")
            run(tool, reviewer, policy)
            assertEquals("c", tool.judgedIn)
            assertEquals("the card's words", reviewer.seen.single().summary)
        }
    }

    @Test
    fun `what leaves the phone, or always confirms, runs on the reviewer's word alone`() = runTest {
        for (tool in listOf(FakeTool("github_comment"), FakeTool("email_send", confirm = "Sends an email"), FakeTool("delete_path", confirm = "In a connected folder", clearance = ReviewerClearance.USER_UNLESS_AUTO))) {
            val reviewer = says(Verdict.ALLOW)
            val ran = run(tool, reviewer)
            assertEquals(1, tool.runs, tool.spec.name)
            assertTrue(ran.asked.isEmpty(), tool.spec.name)
            assertEquals(1, reviewer.seen.size)
            assertEquals(listOf(ApprovalDecision.REVIEWER_ALLOWED), ran.store.decisions)
        }
    }

    @Test
    fun `a block never waits for the user, and the agent is told to carry on`() = runTest {
        val tool = FakeTool("github_comment")
        val ran = run(tool, says(Verdict.DENY, "posts a key"), calls = 8)
        assertEquals(0, tool.runs)
        assertTrue(ran.asked.isEmpty())
        assertEquals(8, ran.events.filterIsInstance<AgentEvent.ReviewerBlocked>().size)
        assertTrue("posts a key" in ran.store.results().first() && "finish the rest" in ran.store.results().first())
    }

    @Test
    fun `only an agent that is stuck comes to the user`() = runTest {
        val ran = run(FakeTool("github_comment"), says(Verdict.DENY), calls = 9)
        assertEquals("Reviewer would block this: because", ran.asked.single().reviewerNote)
    }

    @Test
    fun `Auto turned on or off while the task runs counts from its next step`() = runTest {
        val reviewer = says(Verdict.ALLOW)
        val auto = ReviewerSetup(reviewer, ReviewerMode.AUTO)
        for (on in listOf(true, false)) {
            val modes = mutableListOf<ReviewerMode>()
            val ran = run(FakeTool("github_comment"), reviewer, calls = 3, from = auto.takeIf { !on }) { was ->
                modes += was
                // Switched while the first step ran.
                if (modes.size == 2) ReviewerChange(auto.takeIf { on }) else null
            }
            assertEquals(if (on) listOf("call1") else listOf("call2", "call3"), ran.asked.map { it.callId }, "on: $on")
            val (before, after) = if (on) ReviewerMode.OFF to ReviewerMode.AUTO else ReviewerMode.AUTO to ReviewerMode.OFF
            assertEquals(listOf(before, before, after), modes)
        }
    }

    @Test
    fun `a payment asks`() = runTest {
        val tool = FakeTool("browser_click", confirm = "Buy now")
        val ran = run(tool, says(Verdict.ASK, "pays 8 EUR"))
        assertEquals("Reviewer: pays 8 EUR", ran.asked.single().reviewerNote)
        assertEquals(1, tool.runs)
    }

    @Test
    fun `a tool the user set to Ask, and a saved login, still ask`() = runTest {
        for ((tool, chosen) in listOf(FakeTool("write_file") to true, FakeTool("browser_login", clearance = ReviewerClearance.USER_ONLY) to false)) {
            val reviewer = says(Verdict.ALLOW)
            val ran = run(tool, reviewer, chosen = chosen)
            assertEquals(1, ran.asked.size, tool.spec.name)
            assertTrue(reviewer.seen.isEmpty(), tool.spec.name)
        }
    }

    @Test
    fun `a workflow's approval point is the user's, a tool it only didn't list is Auto's`() = runTest {
        val plan = WorkflowPlan("w", "Deploy", "deploy", tools = listOf("write_file"), approvals = listOf("github_comment"))
        for ((name, asks) in listOf("github_comment" to 1, "email_send" to 0)) {
            val why = WorkflowScope.escalation(plan, name, JsonObject(emptyMap()), observation = false)
            val ran = run(FakeTool(name), says(Verdict.ALLOW), escalate = why)
            assertEquals(asks, ran.asked.size, name)
        }
        assertFalse(WorkflowScope.unlisted("a needs your approval.\nasks before this step"))
    }

    @Test
    fun `an on-device chat runs what needs no check and asks for the rest`() = runTest {
        for ((name, asks) in listOf("write_file" to 0, "github_comment" to 1)) for (policy in listOf(ToolPolicy.ASK, ToolPolicy.ALLOW)) {
            val ran = run(FakeTool(name), NoReviewer(onDevice = true), policy = policy)
            assertEquals(if (policy == ToolPolicy.ALLOW) 0 else asks, ran.asked.size, "$name $policy")
        }
    }

    @Test
    fun `on a machine of the user's every command and change is checked`() = runTest {
        suspend fun checks(name: String, args: String, remote: Boolean) =
            AutoMode.checks(FakeTool(name), Json.parseToJsonElement(args) as JsonObject, asks = false, remote = remote)
        assertEquals(listOf(false, true), listOf(false, true).map { checks("run_command", """{"command":"ls"}""", it) })
        assertEquals(listOf(false, true), listOf(false, true).map { checks("write_file", """{"path":"a"}""", it) })
    }

    @Test
    fun `a long call is shown from both ends`() {
        val shown = ReviewContext.autoArgs("a".repeat(40_000) + "rm -rf /")
        assertTrue(shown.endsWith("rm -rf /") && "left out: 16008 characters" in shown)
    }

    @Test
    fun `without an answer the step is tried again, then left out`() = runTest {
        for (silent in listOf(Reviewer { null }, Reviewer { delay(60_000); null }, Reviewer { throw ReviewerUnavailable("not a verdict") })) {
            val tool = FakeTool("github_comment")
            val ran = run(tool, silent)
            assertEquals(2, silent.seen.size)
            assertEquals(0, tool.runs)
            assertTrue(ran.asked.isEmpty())
            assertTrue(AutoReview.UNCHECKED in ran.store.results().single())
        }
    }

    @Test
    fun `a check that can't work until the user fixes it says so`() = runTest {
        for (broken in listOf(Reviewer { throw LlmException("bad key", 401, kind = LlmFailure.AUTH) }, Reviewer { throw LlmException("no such model", 404) })) {
            val ran = run(FakeTool("github_comment"), broken)
            assertTrue(ran.asked.single().reviewerNote!!.endsWith("you decide."))
        }
    }

    @Test
    fun `the reviewer is told what the agent was doing`() = runTest {
        val reviewer = says(Verdict.ALLOW)
        run(FakeTool("github_comment"), reviewer, calls = 2)
        val last = reviewer.seen.last()
        assertEquals(listOf("""github_comment {"path":"a1"}"""), last.earlier)
        assertTrue(last.auto && "<earlier_actions>" in last.render())
        assertEquals(ReviewerPrompt.AUTO, ReviewerPrompt.system(last))
    }

    @Test
    fun `a saved key across a cut is taken out whole, in every part the reviewer is told`() = runTest {
        val key = "QZVK-correct-horse"
        fun across(at: Int, before: Int = 0) = "x y ".repeat(at).take(at - before - 4) + key
        val scrubber = SecretScrubber(listOf(key))
        val scrub: (String) -> String = scrubber::scrub
        val typed = Message("u", "c", Role.USER, listOf(Part.Text(across(ReviewContext.MAX_MESSAGE_CHARS) + " fix it")), 0)
        val told = listOf(
            trustedUserMessages(listOf(typed), scrub = scrub).single(),
            reviewChecklist(listOf(across(ReviewContext.MAX_PLAN_CHARS, before = 4) to TodoStatus.PENDING), scrub),
            AutoMode.earlier(sequenceOf("run" to across(240)), scrub).single(),
        )
        told.forEach { assertFalse(key.take(4) in it, it.takeLast(40)) }

        // In a run: the arguments in both forms, a summary that a tool shortens, and why it asks.
        for (mode in listOf(ReviewerMode.AUTO, ReviewerMode.REVIEW_ASKS)) {
            val reviewer = says(Verdict.ALLOW)
            val cut = if (mode == ReviewerMode.AUTO) ReviewContext.AUTO_ARGS_CHARS / 2 else ReviewContext.MAX_ARGS_CHARS
            val tool = FakeTool("github_comment", confirm = "It goes to $key")
            val path = across(cut, before = "{\"path\":\"".length) + "z ".repeat(ReviewContext.AUTO_ARGS_CHARS)
            run(tool, reviewer, from = ReviewerSetup(reviewer, mode, scrubber = scrubber), path = path)
            val ctx = reviewer.seen.single()
            assertFalse(key.take(4) in ctx.render(), mode.name)
            assertEquals("It goes to [secret]", ctx.confirmReason)
            // A tool's own summary of a call shortens what it says.
            run(FakeTool("github_comment", words = 8), reviewer, from = ReviewerSetup(reviewer, mode, scrubber = scrubber), path = "to: $key")
            assertEquals("to: [sec", reviewer.seen.last().summary)
        }
    }

    @Test
    fun `Deny and read-only runs are as strict as ever`() = runTest {
        for ((policy, readOnly) in listOf(ToolPolicy.DENY to false, ToolPolicy.ASK to true)) {
            val tool = FakeTool("write_file")
            val reviewer = says(Verdict.ALLOW)
            val ran = run(tool, reviewer, policy = policy, readOnly = readOnly)
            assertEquals(0, tool.runs)
            assertTrue(ran.asked.isEmpty() && reviewer.seen.isEmpty())
        }
    }
}
