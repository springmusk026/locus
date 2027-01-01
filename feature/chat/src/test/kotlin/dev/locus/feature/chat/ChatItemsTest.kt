package dev.locus.feature.chat

import dev.locus.core.model.AgentControlTools
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProposedPlan
import dev.locus.core.model.Role
import dev.locus.core.designsystem.UiText
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatItemsTest {
    private fun msg(id: String, role: Role, vararg parts: Part) = Message(id, "c", role, parts.toList(), 0)

    @Test
    fun `a plan waits until the user answers, and approval is recognised`() {
        val plan = ChatItem.Plan("p", ProposedPlan("T", listOf("a")), PlanStatus.Waiting)
        assertEquals(PlanStatus.Waiting, (resolvePlans(listOf(plan)).single() as ChatItem.Plan).status)
        val approved = resolvePlans(listOf(plan, ChatItem.User("u", AgentControlTools.PLAN_APPROVED)))
        assertEquals(PlanStatus.Approved, (approved.first() as ChatItem.Plan).status)
        val changed = resolvePlans(listOf(plan, ChatItem.User("u", "Change the plan: skip step 2")))
        assertEquals(PlanStatus.Answered, (changed.first() as ChatItem.Plan).status)
    }

    @Test
    fun `only the latest turn's checklist is current`() {
        val todos = """{"todos":[{"content":"A","status":"pending"}]}"""
        val earlier = listOf(
            msg("u1", Role.USER, Part.Text("first")),
            msg("a1", Role.ASSISTANT, Part.ToolCall("t1", AgentControlTools.TODO_WRITE, todos)),
            msg("r1", Role.TOOL, Part.ToolResult("t1", AgentControlTools.TODO_WRITE, "ok")),
        )
        assertEquals(1, currentTodos(earlier)?.size)
        assertNull(currentTodos(earlier + msg("u2", Role.USER, Part.Text("next"))))
    }

    @Test
    fun `reasoning sits in the steps when the step called tools, above the reply otherwise, and checklist calls are hidden`() {
        val step = msg(
            "a1", Role.ASSISTANT,
            Part.Reasoning("look first", 2_000),
            Part.ToolCall("t1", "read_file", "{}"),
            Part.ToolCall("t2", AgentControlTools.TODO_WRITE, """{"todos":[]}"""),
        )
        val reply = msg("a2", Role.ASSISTANT, Part.Reasoning("now answer", 1_000), Part.Text("Done."))
        val items = turnItems(listOf(step, reply), emptyMap())
        val thoughts = items.filterIsInstance<ChatItem.Thought>()
        assertEquals(listOf(true, false), thoughts.map { it.inSteps })
        assertTrue(items.none { it is ChatItem.ToolCall && it.name == AgentControlTools.TODO_WRITE })
        assertEquals("Done.", (items.last() as ChatItem.Assistant).text)
        assertEquals("Thought for 12s", thoughtLabel(testResources, 12_400))
        assertEquals("Thought", thoughtLabel(testResources, 0))
        assertEquals("Thought for a moment", thoughtLabel(testResources, 400))
        assertEquals("Thought for 2m 5s", thoughtLabel(testResources, 125_000))
    }

    @Test
    fun `sent files become cards after the reply, failed sends stay steps`() {
        val call = msg(
            "a1", Role.ASSISTANT,
            Part.Text("Here is your report."),
            Part.ToolCall("t1", "send_file", """{"path":"/workspace/out/report.pdf","note":"Q3"}"""),
            Part.ToolCall("t2", "send_file", """{"path":"missing.pdf"}"""),
        )
        val results = mapOf(
            dev.locus.core.model.ToolPairs.key("a1", "t1") to Part.ToolResult("t1", "send_file", "Sent out/report.pdf"),
            dev.locus.core.model.ToolPairs.key("a1", "t2") to Part.ToolResult("t2", "send_file", "'missing.pdf' does not exist.", isError = true),
        )
        val items = turnItems(listOf(call), results)
        val card = items.last() as ChatItem.SentFile
        assertEquals("out/report.pdf", card.path)
        assertEquals("Q3", card.note)
        assertTrue(items.any { it is ChatItem.ToolCall && it.name == "send_file" })
    }

    @Test
    fun `branch switchers sit on the edited message and on the reply of a regenerated turn`() {
        val u1 = msg("u1", Role.USER, Part.Text("Hi"))
        val step = msg("a1", Role.ASSISTANT, Part.ToolCall("t1", "read_file", "{}"))
        val result = msg("r1", Role.TOOL, Part.ToolResult("t1", "read_file", "ok"))
        val reply = msg("a2", Role.ASSISTANT, Part.Text("Hello"))
        val u2 = msg("u2", Role.USER, Part.Text("More"))
        val turnBranch = dev.locus.core.model.Branch(1, listOf("old", "a1"))
        val userBranch = dev.locus.core.model.Branch(0, listOf("u2", "u2b"))
        val items = transcriptItems(listOf(u1, step, result, reply, u2), mapOf("a1" to turnBranch, "u2" to userBranch))

        val answer = items.filterIsInstance<ChatItem.Assistant>().single()
        assertEquals(TurnBranch(from = "u1", branch = turnBranch, last = false), answer.turn)
        assertEquals(userBranch, items.filterIsInstance<ChatItem.User>().last().branch)
        assertNull(items.filterIsInstance<ChatItem.User>().first().branch)
        assertTrue(items.none { it is ChatItem.TurnEnd })
    }

    @Test
    fun `a last turn without reply text still offers regenerate`() {
        val u1 = msg("u1", Role.USER, Part.Text("Do it"))
        val step = msg("a1", Role.ASSISTANT, Part.ToolCall("t1", "run_command", "{}"))
        val result = msg("r1", Role.TOOL, Part.ToolResult("t1", "run_command", "failed", isError = true))
        val end = transcriptItems(listOf(u1, step, result)).last()
        assertEquals(ChatItem.TurnEnd("a1:end", TurnBranch(from = "u1", branch = null, last = true)), end)
    }

    @Test
    fun `a message told mid-task is marked, keeps the task's checklist, and isn't taken for plan mode`() {
        val todos = """{"todos":[{"content":"A","status":"in_progress"}]}"""
        val note = Part.Text(dev.locus.core.model.ModeNote.wrap(dev.locus.core.model.ModeNote.MID_TASK))
        val messages = listOf(
            msg("u1", Role.USER, Part.Text("tidy my notes")),
            msg("a1", Role.ASSISTANT, Part.ToolCall("t1", AgentControlTools.TODO_WRITE, todos)),
            msg("r1", Role.TOOL, Part.ToolResult("t1", AgentControlTools.TODO_WRITE, "ok")),
            msg("u2", Role.USER, Part.Text("skip the archive folder"), note),
            msg("a2", Role.ASSISTANT, Part.Text("Got it, skipping the archive.")),
        )
        val users = transcriptItems(messages).filterIsInstance<ChatItem.User>()
        val told = users.single { it.key == "u2" }
        assertTrue(told.midTask)
        assertEquals("skip the archive folder", told.text)
        assertEquals(false, told.planMode)
        assertEquals(1, currentTodos(messages)?.size)
        // The first message of a turn is an ordinary one.
        assertEquals(false, users.single { it.key == "u1" }.midTask)
    }

    @Test
    fun `while the agent waits for an answer the mic stands beside Stop`() {
        val waiting = ComposerFlags(enabled = true, running = true, answering = true, aside = false, asking = false, canSend = false, canListen = true, imeSend = false)
        assertTrue(waiting.micBesideSend)
        assertFalse(waiting.copy(answering = false).micBesideSend)
        assertFalse(waiting.copy(listening = true).micBesideSend)
        assertFalse(waiting.copy(canListen = false).micBesideSend)
    }

    @Test
    fun `while the agent works the composer says the message goes into the task`() {
        assertEquals("Tell Locus while it works…", composerPlaceholder(testResources, asking = false, answering = false, running = true, planMode = false, idle = "Message Locus"))
        assertEquals("Type your answer…", composerPlaceholder(testResources, asking = false, answering = true, running = true, planMode = false, idle = "Message Locus"))
        assertEquals("Ask a side question…", composerPlaceholder(testResources, asking = true, answering = false, running = true, planMode = false, idle = "Message Locus"))
        assertEquals("Describe the task; Locus plans first", composerPlaceholder(testResources, asking = false, answering = false, running = false, planMode = true, idle = "Message Locus"))
        assertEquals("Message Locus", composerPlaceholder(testResources, asking = false, answering = false, running = false, planMode = false, idle = "Message Locus"))
    }

    @Test
    fun `a reply a backup model wrote says so, others don't`() {
        val backup = msg("a1", Role.ASSISTANT, Part.Text("Hi")).copy(
            reply = dev.locus.core.model.ReplyInfo("o", "gpt-x", fallbackFrom = "claude-x (Anthropic)"),
        )
        val own = msg("a2", Role.ASSISTANT, Part.Text("Hi")).copy(reply = dev.locus.core.model.ReplyInfo("a", "claude-x"))
        assertEquals(
            UiText.Res(R.string.chat_fallback_note, UiText.Plain("gpt-x"), "claude-x (Anthropic)"),
            (turnItems(listOf(backup), emptyMap()).single() as ChatItem.Assistant).fallbackNote,
        )
        assertEquals("Answered by gpt-x · claude-x (Anthropic) couldn't answer", (turnItems(listOf(backup), emptyMap()).single() as ChatItem.Assistant).fallbackNote?.asString(testResources))
        // Without a name for the model that answered, the note still says it was a backup.
        val unnamed = backup.copy(reply = backup.reply?.copy(model = null))
        assertEquals("Answered by a backup model · claude-x (Anthropic) couldn't answer", (turnItems(listOf(unnamed), emptyMap()).single() as ChatItem.Assistant).fallbackNote?.asString(testResources))
        assertNull((turnItems(listOf(own), emptyMap()).single() as ChatItem.Assistant).fallbackNote)
    }
    @Test
    fun `a turn that saved to memory ends with a Noted row, failed and unchanged saves don't`() {
        val call = msg(
            "a1", Role.ASSISTANT,
            Part.ToolCall("m1", "memory_save", """{"topic":"Units","summary":"Prefers metric units","content":"Metric."}"""),
            Part.ToolCall("m2", "memory_save", """{"topic":"learned profile","summary":"Vegetarian","content":"- Vegetarian"}"""),
            Part.ToolCall("m3", "memory_save", """{"topic":"secrets","summary":"Bank PIN","content":"1234"}"""),
            Part.ToolCall("m4", "memory_save", """{"topic":"learned profile","summary":"Vegetarian","content":"- Vegetarian"}"""),
        )
        val reply = msg("a2", Role.ASSISTANT, Part.Text("Noted, metric from now on."))
        val results = mapOf(
            dev.locus.core.model.ToolPairs.key("a1", "m1") to Part.ToolResult("m1", "memory_save", "Saved 'units'."),
            dev.locus.core.model.ToolPairs.key("a1", "m2") to Part.ToolResult("m2", "memory_save", "Saved to the profile."),
            dev.locus.core.model.ToolPairs.key("a1", "m3") to Part.ToolResult("m3", "memory_save", "Refused: looks like a secret.", isError = true),
            dev.locus.core.model.ToolPairs.key("a1", "m4") to Part.ToolResult("m4", "memory_save", "Nothing changed: the profile already says that."),
        )
        val items = turnItems(listOf(call, reply), results)
        val noted = items.last() as ChatItem.Noted
        assertEquals(listOf("m1", "m2"), noted.saves.map { it.callId })
        assertEquals(listOf(false, true), noted.saves.map { it.profile })
        assertEquals("Prefers metric units", noted.saves.first().summary)
        // The reply still shows, above the row.
        assertEquals("Noted, metric from now on.", (items[items.size - 2] as ChatItem.Assistant).text)

        val failed = turnItems(listOf(call, reply), results.filterValues { it.callId == "m3" || it.callId == "m4" })
        assertTrue(failed.none { it is ChatItem.Noted })
    }

    @Test
    fun `a reply a router's model wrote names that model, and Compare still knows it by the router`() {
        fun reply(from: String?) = Message(
            "a", "c", Role.ASSISTANT, listOf(Part.Text("Hi")), 1,
            reply = dev.locus.core.model.ReplyInfo("or", "anthropic/claude-sonnet-5.5", fallbackFrom = from),
        )
        val routed = reply("openrouter/auto")
        assertEquals(dev.locus.core.designsystem.UiText.Res(R.string.chat_router_note, "Claude Sonnet 5.5"), fallbackNote(routed))
        assertEquals("openrouter/auto", replyModel(listOf(routed), "a")?.model)
        // The provider switched models by itself: nothing says the asked one couldn't answer, except from Anthropic.
        val switched = reply("anthropic/claude-opus-5.5").copy(format = dev.locus.core.model.ApiFormat.OPENAI_CHAT)
        assertEquals("Answered by claude-sonnet-5.5 instead of claude-opus-5.5", fallbackNote(switched)?.asString(testResources))
        assertEquals("anthropic/claude-opus-5.5", replyModel(listOf(switched), "a")?.model)
        val declined = switched.copy(format = dev.locus.core.model.ApiFormat.ANTHROPIC_MESSAGES)
        assertEquals(R.string.chat_fallback_note, (fallbackNote(declined) as dev.locus.core.designsystem.UiText.Res).id)
        // The router itself failed and a backup answered: that's still a backup's note.
        assertEquals(R.string.chat_fallback_note, (fallbackNote(reply("openrouter/auto (OpenRouter)")) as dev.locus.core.designsystem.UiText.Res).id)
        assertEquals(null, fallbackNote(reply(null)))
    }
}
