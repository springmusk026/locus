package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentStatus
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TokenUsage
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A saved helper's row in its parent's steps card counts its steps, tokens and spend from its rows' roles and usage
 * (#719). Before, it decoded the helper's whole transcript (every message's parts) for those three numbers.
 */
class HelperRowTallyTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    @Test
    fun `a saved helper's row counts its steps, tokens and spend without decoding its transcript`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val parent = g.conversations.create(ScriptedProvider.config.id).id
        val helper = g.conversations.createHelper(
            "helper-1", parent, "call-1", "researcher", "Researcher #1", ScriptedProvider.config.id, null, "You research.",
        ).id
        val reply = ReplyInfo(ScriptedProvider.config.id, "test-model")
        val compacted = TokenUsage(900, 40, cacheRead = 300, serverCompaction = TokenUsage(500, 60))
        listOf(
            Message("u", helper, Role.USER, listOf(Part.Text("Find the docs")), 1),
            Message("a1", helper, Role.ASSISTANT, listOf(Part.Text("x".repeat(5_000))), 2, usage = TokenUsage(1_200, 80, cacheRead = 1_000), reply = reply),
            Message("t1", helper, Role.TOOL, listOf(Part.Text("y".repeat(5_000))), 3),
            // A reply without usage still counts as a step; one with usage but no provider is unpriced.
            Message("a2", helper, Role.ASSISTANT, listOf(Part.Text("thinking")), 4),
            Message("a3", helper, Role.ASSISTANT, listOf(Part.Text("Done.")), 5, usage = compacted),
        ).forEach { g.conversations.append(it) }
        g.conversations.setHelperStatus(helper, SubagentStatus.PARTIAL)
        runCurrent()
        val viewRows = g.database.viewRowReads
        val treeRows = g.database.treeRowReads

        val view = assertNotNull(g.subagents.observeByCall("call-1").first { it != null })

        assertEquals(0, g.database.viewRowReads - viewRows, "no message's content is read for the row")
        assertEquals(0, g.database.treeRowReads - treeRows, "nor the whole tree")
        // What the old code counted from the decoded transcript, and what a continued helper starts from.
        val history = g.conversations.history(helper)
        assertEquals(history.count { it.role == Role.ASSISTANT }, view.steps)
        assertEquals(3, view.steps)
        assertEquals(history.sumOf { m -> m.usage?.let(TaskBudget::budgetTokens) ?: 0L }, view.tokens)
        assertEquals(TaskBudget.budgetTokens(TokenUsage(1_200, 80, cacheRead = 1_000)) + TaskBudget.budgetTokens(compacted), view.tokens)
        val record = assertNotNull(g.subagents.helper(helper))
        assertEquals(record.steps, view.steps)
        assertEquals(record.tokens, view.tokens)
        assertEquals(record.spend, view.spend)
        assertEquals(2, view.spend.priced + view.spend.unpriced, "each request with usage is priced or counted unpriced")
        assertEquals(true, view.partial, "stopped early after working: a partial result")
    }

    @Test
    fun `a helper's row counts on as its chat grows, reading only the new rows`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val parent = g.conversations.create(ScriptedProvider.config.id).id
        val helper = g.conversations.createHelper(
            "helper-2", parent, "call-2", "researcher", "Researcher #2", ScriptedProvider.config.id, null, "You research.",
        ).id
        g.conversations.append(Message("u", helper, Role.USER, listOf(Part.Text("Go")), 1))
        g.conversations.append(Message("a1", helper, Role.ASSISTANT, listOf(Part.Text("one")), 2, usage = TokenUsage(100, 10)))
        runCurrent()
        val viewBefore = g.database.viewRowReads
        val seen = mutableListOf<SubagentView?>()
        backgroundScope.launch { g.subagents.observeByCall("call-2").collect { seen += it } }
        runCurrent()
        assertEquals(1, seen.last()?.steps)
        val before = g.database.usageRowReads

        g.conversations.append(Message("a2", helper, Role.ASSISTANT, listOf(Part.Text("two")), 3, usage = TokenUsage(200, 20)))
        runCurrent()

        assertEquals(2, seen.last()?.steps)
        assertEquals(330L, seen.last()?.tokens)
        assertEquals(1, g.database.usageRowReads - before, "only the row written since")
        assertEquals(0, g.database.viewRowReads - viewBefore, "no message's content is read")
    }
}
