package dev.locus.core.data.widget

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.BudgetLimit
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.data.agent.BudgetPause
import dev.locus.core.data.attention.Attention
import dev.locus.core.data.needsyou.NeedsYouFeed
import dev.locus.core.data.needsyou.Proposal
import dev.locus.core.data.needsyou.ProposalItem
import dev.locus.core.data.needsyou.ProposalState
import dev.locus.core.data.needsyou.ProposalStatus
import dev.locus.core.data.needsyou.ResultItem
import dev.locus.core.data.needsyou.Waiting
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.model.ToolRisk
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Needs you widget's rows, count and redaction (docs/design/needs-you.md, "The widget"). */
class NeedsYouWidgetTest {
    private val noScrub: (String) -> String = { it }
    private val open = AppLockSettings()

    private fun approval(chat: String, title: String = "Trip to Lisbon", redacted: Boolean = false, since: Long = 5) = Waiting.Approval(
        ApprovalRequest(chat, "call-$chat", "email_send", ToolRisk.NETWORK, "Send email to bob@example.com", """{"to":"bob@example.com"}"""),
        title,
        redacted,
        since,
    )

    private fun question(chat: String, title: String = "Fix tests") =
        Waiting.Question(UserQuestion(chat, "q-$chat", "Which branch has the secret fix?", emptyList(), false, true), title, false, 4)

    private fun budget(chat: String) = Waiting.Budget(chat, BudgetPause(BudgetLimit.TOKENS, "Paused"), "Long task", false, 3)

    private fun proposal(id: String, chat: String, state: ProposalState = ProposalState.WAITING) = ProposalItem(
        Proposal(
            id = id, conversationId = chat, taskId = "t", source = "Morning inbox", callId = "k-$id", toolName = "email_send", argumentsJson = "{}",
            summary = "Send email to carol@example.com", reason = null, flags = emptySet(), taintSources = emptySet(), preview = null,
            createdAt = 1, expiresAt = 1_000_000, status = ProposalStatus.PENDING,
        ),
        state,
        "Scheduled: Morning inbox",
        redacted = false,
    )

    private fun result(task: String, chat: String) =
        ResultItem(task, "Digest $task", TaskRunOutcome.DONE, "Your balance is 1,234", null, 2, chat, eventTriggered = false, redacted = false)

    @Test
    fun `it counts what Needs you counts and shows the first three in its order`() {
        val feed = NeedsYouFeed(
            waiting = listOf(approval("a"), question("b")),
            proposals = listOf(proposal("p1", "r1"), proposal("p2", "r1", ProposalState.EXPIRED)),
            results = listOf(result("t1", "r2"), result("t2", "r3")),
        )
        val model = needsYouWidgetModel(feed, open, noScrub)
        // Two waiting, one proposal that can be approved (the expired one isn't counted), two results.
        assertEquals(5, model.count)
        // A result only waits to be read: it's counted apart from what needs an answer.
        assertEquals(3 to 2, model.asks to model.results)
        assertFalse(model.hidden)
        assertEquals(
            listOf(
                NeedsYouWidgetItem(NeedsYouKind.APPROVAL, "Trip to Lisbon", locked = false, chatId = "a"),
                NeedsYouWidgetItem(NeedsYouKind.QUESTION, "Fix tests", locked = false, chatId = "b"),
                // A proposal is approved on its card in Needs you, so its row opens Needs you, as its notification does.
                NeedsYouWidgetItem(NeedsYouKind.PROPOSAL, "Morning inbox", locked = false, chatId = null),
            ),
            model.items,
        )
    }

    @Test
    fun `results, budget pauses and sign-ins open their chats`() {
        val feed = NeedsYouFeed(
            waiting = listOf(budget("c"), Waiting.Agent(Attention.AgentSignIn("d", "Claude"), "Agent chat", false, 2)),
            results = listOf(result("t1", "r2")),
        )
        assertEquals(
            listOf(
                NeedsYouWidgetItem(NeedsYouKind.BUDGET, "Long task", false, "c"),
                NeedsYouWidgetItem(NeedsYouKind.SIGN_IN, "Agent chat", false, "d"),
                NeedsYouWidgetItem(NeedsYouKind.RESULT, "Digest t1", false, "r2"),
            ),
            needsYouWidgetModel(feed, open, noScrub).items,
        )
    }

    @Test
    fun `never what an approval, question, proposal or result says`() {
        val feed = NeedsYouFeed(listOf(approval("a"), question("b")), listOf(proposal("p1", "r1")), listOf(result("t1", "r2")))
        val shown = needsYouWidgetModel(feed, open, noScrub, max = 10).toString()
        listOf("bob@example.com", "secret fix", "carol@example.com", "1,234", "email_send").forEach { assertFalse(it in shown, it) }
    }

    @Test
    fun `a locked chat is never named, even while the session is unlocked`() {
        // redacted = false: the session is unlocked, so Needs you inside Locus names it; the home screen doesn't.
        val feed = NeedsYouFeed(
            waiting = listOf(approval("secret", title = "Secret plans", redacted = false), question("b")),
            proposals = listOf(proposal("p1", "secret")),
            results = listOf(result("t1", "secret")),
        )
        val lock = AppLockSettings(lockedChats = setOf("secret"))
        val model = needsYouWidgetModel(feed, lock, noScrub, max = 10)
        assertEquals(4, model.count)
        assertEquals(
            listOf(
                // It keeps its place and its chat (whose own gate asks), but not what it waits for.
                NeedsYouWidgetItem(NeedsYouKind.WAITING, null, locked = true, chatId = "secret"),
                NeedsYouWidgetItem(NeedsYouKind.QUESTION, "Fix tests", locked = false, chatId = "b"),
                NeedsYouWidgetItem(NeedsYouKind.PROPOSAL, null, locked = true, chatId = null),
                NeedsYouWidgetItem(NeedsYouKind.RESULT, null, locked = true, chatId = "secret"),
            ),
            model.items,
        )
        assertFalse("Secret plans" in model.toString())
        assertFalse("Morning inbox" in model.toString())
        assertFalse("Digest" in model.toString())
    }

    @Test
    fun `with Lock Locus on only the counts show`() {
        val feed = NeedsYouFeed(listOf(approval("a"), question("b")), results = listOf(result("t1", "r2")))
        var scrubbed = 0
        val model = needsYouWidgetModel(feed, AppLockSettings(enabled = true), { scrubbed++; it })
        assertEquals(NeedsYouWidgetModel.Shown(asks = 2, hidden = true, results = 1), model)
        assertEquals(0, scrubbed)
    }

    @Test
    fun `nothing waiting is an empty widget`() {
        assertEquals(NeedsYouWidgetModel.Shown(0), needsYouWidgetModel(NeedsYouFeed(), open, noScrub))
        // Proposals that can't be approved any more aren't counted, nor listed.
        val settled = NeedsYouFeed(proposals = listOf(proposal("p", "r", ProposalState.EXPIRED), proposal("q", "r", ProposalState.FAILED)))
        assertEquals(NeedsYouWidgetModel.Shown(0), needsYouWidgetModel(settled, open, noScrub))
    }

    @Test
    fun `titles are scrubbed and cleaned, and none show when the vault can't be read`() {
        val feed = NeedsYouFeed(
            waiting = listOf(
                approval("a", title = "Deploy with hunter2 **now**"),
                approval("b", title = "A very long chat title that goes on past what one widget line holds"),
                approval("c", title = "   "),
            ),
        )
        val scrub: (String) -> String = { it.replace("hunter2", "[secret]") }
        val items = needsYouWidgetModel(feed, open, scrub).items
        assertEquals("Deploy with [secret] now", items[0].title)
        assertTrue(items[1].title!!.length <= WidgetText.TITLE_MAX)
        assertTrue(items[1].title!!.endsWith("…"))
        // A blank title shows none (the widget says only what the row waits for).
        assertNull(items[2].title)
        assertEquals(listOf(null, null, null), needsYouWidgetModel(feed, open, scrub = null).items.map { it.title })
        assertEquals(listOf("a", "b", "c"), needsYouWidgetModel(feed, open, scrub = null).items.map { it.chatId })
    }
}
