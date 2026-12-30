package dev.locus.feature.activity

import dev.locus.core.designsystem.UiText
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.TASK_BUDGET_ENTRY
import org.junit.Assert.assertEquals
import org.junit.Test

class RunsTest {
    private val min = 60_000L
    private var n = 0

    private fun call(chat: String, at: Long, decision: ApprovalDecision = ApprovalDecision.AUTO_ALLOWED, error: Boolean = false) =
        AuditEntry("e${n++}", chat, "c$n", "read_file", "{}", decision, "", error, at, at + 1_000)

    private fun runs(vararg oldestFirst: AuditEntry) = clusterRuns(oldestFirst.reversed(), { RunChat(UiText.Plain(it), exists = true) })

    @Test fun `close calls in one chat make one run, oldest first`() {
        val r = runs(call("a", 0), call("a", 5 * min), call("a", 14 * min))
        assertEquals(1, r.size)
        assertEquals(listOf("e0", "e1", "e2"), r[0].entries.map { it.id })
    }

    @Test fun `a quiet gap over ten minutes starts a new run, newest run first`() {
        val r = runs(call("a", 0), call("a", 30 * min), call("a", 31 * min))
        assertEquals(listOf(2, 1), r.map { it.entries.size })
    }

    @Test fun `interleaved chats are clustered separately`() {
        val r = runs(call("a", 0), call("b", 1 * min), call("a", 2 * min), call("b", 3 * min))
        assertEquals(listOf("b", "a"), r.map { it.conversationId })
        assertEquals(listOf(2, 2), r.map { it.entries.size })
    }

    @Test fun `a task's budget entries stay in the run but aren't actions or approvals`() {
        val budget = AuditEntry("b", "a", "budget-1", TASK_BUDGET_ENTRY, "{}", ApprovalDecision.USER_APPROVED, "", false, min, min)
        val r = runs(call("a", 0, ApprovalDecision.USER_APPROVED), budget, call("a", 2 * min)).single()
        assertEquals(3, r.entries.size)
        assertEquals(2, r.actions)
        assertEquals(1, r.asked)
    }

    @Test fun `declines are not failures, and asked counts the user's decisions`() {
        val r = runs(
            call("a", 0, ApprovalDecision.USER_DENIED, error = true),
            call("a", min, ApprovalDecision.USER_APPROVED, error = true),
            call("a", 2 * min, ApprovalDecision.POLICY_DENIED, error = true),
        ).single()
        assertEquals(1, r.failed)
        assertEquals(2, r.asked)
    }

    @Test fun `the run key stays put as newer calls arrive`() {
        val before = runs(call("a", 0)).single().key
        n = 0
        val after = runs(call("a", 0), call("a", min)).single().key
        assertEquals(before, after)
    }

    @Test fun `a day's rows are its runs, and only an open one's calls`() {
        val (first, second) = runs(call("a", 0), call("a", min), call("b", 60 * min))
        assertEquals(listOf(DayRow.Head(first, false), DayRow.Head(second, false)), dayRows(listOf(first, second), emptySet(), emptySet()))
        assertEquals(
            listOf(DayRow.Head(first, false), DayRow.Head(second, true)) + second.entries.map { DayRow.Call(second, it) } + DayRow.Foot(second),
            dayRows(listOf(first, second), setOf(second.key), emptySet()),
        )
    }

    @Test fun `an open run is a list of its own, so its calls don't run into the next run`() {
        val (first, second, third, fourth) = runs(call("a", 0), call("b", 60 * min), call("c", 120 * min), call("d", 180 * min))
        fun groups(vararg open: Run) = joinedGroups(dayRows(listOf(first, second, third, fourth), open.map { it.key }.toSet(), emptySet())).map { rows -> rows.map { it.run }.distinct() }
        assertEquals("closed runs stay one list", listOf(listOf(first, second, third, fourth)), groups())
        assertEquals(listOf(listOf(first), listOf(second), listOf(third, fourth)), groups(second))
        assertEquals("two open ones side by side", listOf(listOf(first, second), listOf(third), listOf(fourth)), groups(third, fourth))
        assertEquals(emptyList<List<DayRow>>(), joinedGroups(emptyList()))
    }

    @Test fun `in a deleted chat's own view an open run ends with its calls`() {
        val run = runs(call("a", 0)).single().let { it.copy(chat = it.chat.copy(exists = false)) }
        fun last(inChat: Boolean) = dayRows(listOf(run), setOf(run.key), emptySet(), inChat).last()
        assertEquals(DayRow.Foot(run), last(inChat = false))
        assertEquals(DayRow.Call(run, run.entries.single()), last(inChat = true))
    }

    @Test fun `a long run shows its last 40 calls and says how many came before, until asked for all`() {
        val run = runs(*Array(43) { call("a", it * 1_000L) }).single()
        val short = dayRows(listOf(run), setOf(run.key), emptySet())
        assertEquals(DayRow.Earlier(run, 3), short[1])
        assertEquals(run.entries.drop(3), short.filterIsInstance<DayRow.Call>().map { it.entry })
        val all = dayRows(listOf(run), setOf(run.key), setOf(run.key))
        assertEquals(run.entries, all.filterIsInstance<DayRow.Call>().map { it.entry })
        assertEquals("every row has its own key", all.size, all.map { it.key }.toSet().size)
    }

    @Test fun `a helper's run is named after its job and its chat, or a deleted chat`() {
        assertEquals(UiText.Res(R.string.activity_helper_chat, "Research", UiText.Plain("Trip plans")), helperTitle("research", "Trip plans"))
        assertEquals(UiText.Res(R.string.activity_helper_chat, "Research", UiText.Res(R.string.activity_deleted_chat)), helperTitle("research", null))
        assertEquals(UiText.Res(R.string.activity_helper_chat_untyped, UiText.Plain("Trip plans")), helperTitle(null, "Trip plans"))
    }
}
