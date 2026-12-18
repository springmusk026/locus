package dev.locus.core.data.tasks

import org.junit.Test
import kotlin.test.assertEquals

/** [runChatsToDelete]: which of a task's run chats (newest first) its retention deletes. */
class RunRetentionRuleTest {
    private fun run(id: String) = RunChat(id, touched = false, inFlight = false)
    private fun touched(id: String) = RunChat(id, touched = true, inFlight = false)
    private fun inFlight(id: String) = RunChat(id, touched = false, inFlight = true)

    @Test
    fun `keeps the newest untouched chats and deletes the rest`() {
        val chats = (1..6).map { run("r$it") }
        assertEquals(listOf("r4", "r5", "r6"), runChatsToDelete(chats, keep = 3))
        assertEquals(listOf("r2", "r3", "r4", "r5", "r6"), runChatsToDelete(chats, keep = 1))
    }

    @Test
    fun `touched chats are never deleted and don't count toward the number kept`() {
        val chats = listOf(touched("t1"), run("r1"), touched("t2"), run("r2"), run("r3"), touched("t3"), run("r4"))
        assertEquals(listOf("r3", "r4"), runChatsToDelete(chats, keep = 2))
        // Every chat touched: nothing goes.
        assertEquals(emptyList(), runChatsToDelete(listOf(touched("a"), touched("b"), touched("c")), keep = 1))
    }

    @Test
    fun `a chat a run writes to now is never deleted`() {
        // The run going now is the newest, and counts as one of those kept.
        assertEquals(listOf("r3"), runChatsToDelete(listOf(inFlight("now"), run("r2"), run("r3")), keep = 2))
        // One past the number kept (a run that never closed its chat) stays too.
        assertEquals(listOf("r2"), runChatsToDelete(listOf(run("r1"), run("r2"), inFlight("stuck")), keep = 1))
    }

    @Test
    fun `All keeps everything`() {
        val chats = (1..300).map { run("r$it") }
        assertEquals(emptyList(), runChatsToDelete(chats, keep = KeepRuns.ALL))
        assertEquals(emptyList(), runChatsToDelete(chats, keep = -1))
    }

    @Test
    fun `fewer chats than the number kept deletes nothing`() {
        assertEquals(emptyList(), runChatsToDelete(listOf(run("r1"), run("r2")), keep = 10))
        assertEquals(emptyList(), runChatsToDelete(listOf(run("r1"), run("r2")), keep = 2))
        assertEquals(emptyList(), runChatsToDelete(emptyList(), keep = 10))
    }

    @Test
    fun `the sheet offers the last 10, 50 and 200, and all, with 50 for a new task`() {
        assertEquals(listOf(10, 50, 200, 0), KeepRuns.CHOICES)
        // A value the sheet doesn't offer shows as the default.
        assertEquals(listOf(10, 50, 200, 0, 50, 50), listOf(10, 50, 200, 0, 30, -5).map(KeepRuns::offered))
        assertEquals(50, dev.locus.core.model.ScheduledTask("t", "T", "p", 60, true, null, null).keepRuns)
        assertEquals(50, dev.locus.core.database.ScheduledTaskEntity("t", "T", "p", 60, true, 0, null, null, null).keepRuns)
    }
}
