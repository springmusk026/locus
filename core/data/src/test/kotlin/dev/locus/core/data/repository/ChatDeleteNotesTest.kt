package dev.locus.core.data.repository

import dev.locus.core.data.export.ShareCopies
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.RememberedApproval
import dev.locus.core.testing.Steps
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which chats a start cleans up after ([ChatDeleter.finishCutShort]), and which it never touches. */
class ChatDeleteNotesTest {
    @get:Rule val temp = TemporaryFolder()

    private val dir get() = File(temp.root, "notes")
    private var settled = true

    /** Another process's notes: each one here is a process of its own. */
    private fun TestScope.notes() = ChatDeleteNotes(dir, StandardTestDispatcher(testScheduler), { settled })

    /** With [Steps], which stop nothing here, the queue's files are written on the test's own time. */
    private fun TestScope.graph() = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler), steps = Steps())

    private fun TestScope.deleter(g: TestGraph, notes: ChatDeleteNotes, copies: ShareCopies? = null) = ChatDeleter(
        g.conversations, g.runner, browser = null, drafts = null, external = null, appLock = null,
        shareCopies = copies, notes = notes, io = StandardTestDispatcher(testScheduler),
    )

    private suspend fun TestGraph.approve(chat: String) =
        settingsRepository.addRememberedApproval(RememberedApproval("rule-$chat", "run_command", ApprovalScopeKind.entries.first(), "x", conversationId = chat, createdAt = 1))

    private fun TestGraph.approved() = settingsStore.value.rememberedApprovals.map { it.conversationId }.toSet()

    private suspend fun leave(notes: ChatDeleteNotes, vararg chats: String) = notes.open(ChatDeleteNote(chats.associateWith { emptyList() }))

    @Test
    fun `only a noted chat that is gone is cleaned up`() = runTest {
        val g = graph()
        val there = g.conversations.create(null).id
        // "new" has no row yet: a chat about to be made. Nobody deleted it.
        listOf(there, "gone", "new").forEach { g.approve(it) }
        leave(notes(), there, "gone")
        assertEquals(1, deleter(g, notes()).finishCutShort())
        assertEquals(setOf<String?>(there, "new"), g.approved())
        assertEquals(emptyList(), dir.list().orEmpty().toList())
        assertEquals(0, deleter(g, notes()).finishCutShort())
    }

    @Test
    fun `nothing is cleaned up while a restore may still be rolled back`() = runTest {
        val g = graph()
        g.approve("gone")
        leave(notes(), "gone")
        settled = false
        assertEquals(0, deleter(g, notes()).finishCutShort())
        assertEquals(setOf<String?>("gone"), g.approved())
        settled = true
        assertEquals(1, deleter(g, notes()).finishCutShort())
        assertEquals(emptySet(), g.approved())
    }

    @Test
    fun `a delete of this process is its own to finish`() = runTest {
        val g = graph()
        g.approve("going")
        val notes = notes()
        val open = leave(notes, "going")
        assertEquals(0, deleter(g, notes).finishCutShort())
        assertEquals(setOf<String?>("going"), g.approved())
        notes.drop(open)
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }

    @Test
    fun `a chat whose rows couldn't be deleted keeps everything`() = runTest {
        val g = graph()
        val chat = g.conversations.create(null).id
        g.approve(chat)
        g.database.failChatDelete = IllegalStateException("database is locked")
        assertTrue(runCatching { deleter(g, notes()).delete(chat, external = false) }.isFailure)
        assertEquals(setOf<String?>(chat), g.approved())
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }

    @Test
    fun `a note that makes no sense goes and says nothing`() = runTest {
        val g = graph()
        g.approve("a")
        dir.mkdirs()
        File(dir, "x.json").writeText("{\"chats\":")
        File(dir, "y.tmp").writeText("{\"chats\":{\"a\":[]}}")
        assertEquals(0, deleter(g, notes()).finishCutShort())
        assertEquals(setOf<String?>("a"), g.approved())
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }

    @Test
    fun `a copy another app may be reading goes at a later start`() = runTest {
        val g = graph()
        var now = System.currentTimeMillis()
        val copies = ShareCopies({ temp.root }, { emptyList() }, { now }, StandardTestDispatcher(testScheduler))
        val chat = g.conversations.create(null).id
        val copy = File(copies.dir(chat), "chat.md").apply { writeText("shared") }
        deleter(g, notes(), copies).delete(chat, external = false)
        assertTrue(copy.exists())
        now += 2 * ShareCopies.READ_GRACE_MS
        assertEquals(1, deleter(g, notes(), copies).finishCutShort())
        assertFalse(copy.exists())
        assertEquals(emptyList(), dir.list().orEmpty().toList())
    }
}
