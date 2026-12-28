package dev.locus.feature.chat

import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.model.Conversation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

/**
 * Home's recent files ([recentFilesOn]) walk the workspace again only when a chat was written in or rewound. Before, every
 * chat-list emission (a rename, a pin, a helper's status) walked it, once a second at most.
 */
class HomeRecentFilesTest {
    private fun chat(id: String, updatedAt: Long, title: String = "Chat", pinned: Boolean = false) =
        Conversation(id, title, null, "", 1, updatedAt, pinned)

    private val file = WorkspaceEntry("notes.md", "notes.md", false, 5, 1)

    @Test
    fun `renames and pins don't walk the workspace, a write in a chat does`() = runTest {
        val chats = MutableSharedFlow<List<Conversation>>()
        var walks = 0
        val shown = mutableListOf<List<WorkspaceEntry>>()
        backgroundScope.launch { recentFilesOn(chats) { walks++; listOf(file) }.collect { shown += it } }
        runCurrent()

        chats.emit(listOf(chat("a", 10), chat("b", 5)))
        advanceTimeBy(1_001)
        assertEquals(1, walks)
        // A rename, a pin and a title: the list changes, nobody wrote in a chat.
        chats.emit(listOf(chat("a", 10, title = "Trip"), chat("b", 5)))
        advanceTimeBy(1_001)
        chats.emit(listOf(chat("a", 10, title = "Trip", pinned = true), chat("b", 5)))
        advanceTimeBy(1_001)
        chats.emit(listOf(chat("a", 10, title = "Trip", pinned = true), chat("b", 5, title = "Notes")))
        advanceTimeBy(1_001)
        assertEquals(1, walks)
        // The agent wrote in b.
        chats.emit(listOf(chat("a", 10, title = "Trip", pinned = true), chat("b", 20, title = "Notes")))
        advanceTimeBy(1_001)
        assertEquals(2, walks)
        assertEquals(listOf(emptyList(), listOf(file), listOf(file)), shown)
    }

    @Test
    fun `a rewind, which restores files and only moves the shown branch, walks again`() = runTest {
        val chats = MutableSharedFlow<List<Conversation>>()
        var walks = 0
        backgroundScope.launch { recentFilesOn(chats) { walks++; listOf(file) }.collect {} }
        runCurrent()

        chats.emit(listOf(chat("a", 10).copy(activeLeafId = "m9")))
        advanceTimeBy(1_001)
        assertEquals(1, walks)
        // Rewind: the leaf goes back to an earlier message, the chat's last activity stays.
        chats.emit(listOf(chat("a", 10).copy(activeLeafId = "m4")))
        advanceTimeBy(1_001)
        assertEquals(2, walks)
    }

    @Test
    fun `the first walk doesn't wait, a burst of writes after it walks once, and a walk that fails shows no files`() = runTest {
        val chats = MutableSharedFlow<List<Conversation>>()
        var walks = 0
        val shown = mutableListOf<List<WorkspaceEntry>>()
        backgroundScope.launch { recentFilesOn(chats) { if (walks++ == 0) listOf(file) else error("unreadable") }.collect { shown += it } }
        runCurrent()

        chats.emit(listOf(chat("a", 1)))
        runCurrent()
        assertEquals(listOf(emptyList(), listOf(file)), shown)
        repeat(10) { chats.emit(listOf(chat("a", 10L + it))) }
        advanceTimeBy(1_001)
        assertEquals(2, walks)
        assertEquals(listOf(emptyList(), listOf(file), emptyList()), shown)
    }

    @Test
    fun `home shows the last files at once when it comes back`() = runTest {
        val chats = MutableStateFlow(listOf(chat("a", 1)))
        val files = recentFilesOn(chats) { listOf(file) }
        assertEquals(listOf(emptyList(), listOf(file)), files.take(2).toList())
        assertEquals(listOf(file), files.first())
    }
}
