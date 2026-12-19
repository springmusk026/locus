package dev.locus.feature.chat

import dev.locus.core.model.Conversation
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The rules of selecting several chats in All chats (docs/design/chat-selection.md). */
class ChatSelectionTest {
    private fun row(
        id: String,
        pinned: Boolean = false,
        running: Boolean = false,
        approval: Boolean = false,
        agent: Boolean = false,
        redacted: Boolean = false,
    ) = ConversationRow(
        Conversation(id, if (redacted) "" else "Chat $id", null, "s", 0, 0, pinned = pinned),
        running = running,
        needsApproval = approval,
        agent = if (agent) RowAgent("claude-acp", "Claude Code") else null,
        locked = redacted,
        redacted = redacted,
    )

    @Test
    fun `a tap adds a chat to the selection and a second tap takes it out`() {
        val one = emptySet<String>().toggled("a")
        assertEquals(setOf("a"), one)
        assertEquals(setOf("a", "b"), one.toggled("b"))
        assertEquals(setOf("b"), one.toggled("b").toggled("a"))
    }

    @Test
    fun `the selection keeps only chats still shown`() {
        val shown = listOf(row("a"), row("c"))
        assertEquals(setOf("a"), setOf("a", "b").within(shown), "a chat deleted or filtered out leaves the selection")
        assertEquals(emptySet(), setOf("x").within(emptyList()))
        val untouched = setOf("a", "c")
        assertTrue(untouched.within(shown) == untouched)
    }

    @Test
    fun `select all adds every chat shown and keeps what was selected`() {
        assertEquals(setOf("a", "b", "c"), setOf("a").withAll(listOf(row("b"), row("c"))))
    }

    @Test
    fun `the selected rows come in the list's order`() {
        val rows = listOf(row("a"), row("b"), row("c"))
        assertEquals(listOf("a", "c"), rows.selectedOf(setOf("c", "a")).map { it.conversation.id })
    }

    @Test
    fun `pin pins all unless every selected chat is pinned already`() {
        assertTrue(listOf(row("a", pinned = true), row("b")).pinsAll())
        assertFalse(listOf(row("a", pinned = true), row("b", pinned = true)).pinsAll())
    }

    @Test
    fun `a delete counts the chats working and the coding-agent chats it stops`() {
        val plan = deletePlan(listOf(row("a", running = true), row("b", approval = true), row("c", agent = true), row("d", redacted = true)))
        assertEquals(listOf("a", "b", "c", "d"), plan.ids)
        assertEquals(2, plan.working, "running and waiting for an approval both stop")
        assertEquals(1, plan.agents)
        assertEquals(DeletePlan(listOf("e"), 0, 0), deletePlan(listOf(row("e"))))
    }

    @Test
    fun `a delete counts the locked chats, and only working chats need the confirm sheet`() {
        val plan = deletePlan(listOf(row("a"), row("b", redacted = true), row("c", redacted = true, agent = true)))
        assertEquals(2, plan.locked)
        assertTrue(plan.needsUnlock)
        assertFalse(plan.needsConfirm, "idle chats, locked and agent chats included, are undoable")
        val open = deletePlan(listOf(row("d"), row("e", agent = true)))
        assertEquals(0, open.locked)
        assertFalse(open.needsUnlock)
        assertFalse(open.needsConfirm)
        assertTrue(deletePlan(listOf(row("f", running = true), row("g"))).needsConfirm)
        assertTrue(deletePlan(listOf(row("h", approval = true))).needsConfirm)
    }

    @Test
    fun `an export leaves locked chats out and says how many`() {
        val plan = exportPlan(listOf(row("a"), row("b", redacted = true), row("c", agent = true)))
        assertEquals(listOf("a", "c"), plan.ids)
        assertEquals(1, plan.lockedOut)
        assertEquals(ExportPlan(emptyList(), 2), exportPlan(listOf(row("x", redacted = true), row("y", redacted = true))))
    }

    @Test
    fun `chats exported together get distinct file names`() {
        assertEquals(
            listOf("Notes 2026-12-17.md", "Notes 2026-12-17 (2).md", "Plan.md", "notes 2026-12-17 (3).md", "README"),
            distinctNames(listOf("Notes 2026-12-17.md", "Notes 2026-12-17.md", "Plan.md", "notes 2026-12-17.md", "README")),
        )
    }

    @Test
    fun `the selection is saved as a list and restored as the same set`() {
        val scope = object : androidx.compose.runtime.saveable.SaverScope {
            override fun canBeSaved(value: Any) = true
        }
        val saved = with(SelectionSaver) { scope.save(setOf("b", "a")) }!!
        assertEquals(arrayListOf("b", "a"), saved)
        assertEquals(setOf("a", "b"), SelectionSaver.restore(saved))
    }
}
