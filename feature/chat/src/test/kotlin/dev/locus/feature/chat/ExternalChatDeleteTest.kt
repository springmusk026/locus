package dev.locus.feature.chat

import dev.locus.core.data.acp.AgentAttachments
import dev.locus.core.data.export.ShareCopies
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import dev.locus.feature.chat.agents.ExternalChatViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Deleting a coding agent's chat from its own screen leaves nothing of it behind (#702), as from the chat list. */
class ExternalChatDeleteTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val temp = TemporaryFolder()
    private val host = ViewModelHost()

    private val settings = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id)

    /** An agent chat with a share copy older than the grace period, a lock entry and a draft, and its screen's model. */
    private class Chat(val graph: TestGraph, val id: String, val copy: File, val lock: AppLock, val drafts: ChatDrafts, val vm: ExternalChatViewModel) {
        suspend fun cleanedUp() = !copy.exists() && !lock.storedSettings().lockedChats.contains(id) && drafts.get(id) == null
    }

    private suspend fun TestScope.chat(): Chat {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val drafts = ChatDrafts(dir = null)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val copies = ShareCopies.withoutVault(temp.newFolder("cache"))
        val deleter = ChatDeleter(g.conversations, g.runner, g.browser, drafts, g.externalAgents, lock, copies, io = g.io)
        val deletes = StagedChatDeletes(backgroundScope, g.conversations, g.runner, deleter, drafts, g.externalAgents)
        val id = g.externalAgents.create("claude-acp", projectId = null, hostId = null)
        // A share copy older than the grace period (a younger one is kept for the app reading it), a lock entry and a draft.
        val copy = File(copies.dir(id), "full-text.txt").apply {
            writeText("x")
            setLastModified(System.currentTimeMillis() - 2 * ShareCopies.READ_GRACE_MS)
        }
        lock.setChatLocked(id, true)
        drafts.set(id, "unsent")
        assertTrue(copy.exists())
        assertTrue(lock.storedSettings().lockedChats.contains(id))

        val attachments = AgentAttachments(g.workspace, { _, _ -> "" }, { emptyList() }, snapshots = File(g.context.cacheDir, "agent-files"))
        val vm = host.add(
            ExternalChatViewModel(id, g.externalAgents, g.changes, g.workspaceRepository, g.conversations, drafts, g.workspace, g.projects, attachments, deletes),
        )
        return Chat(g, id, copy, lock, drafts, vm)
    }

    @Test
    fun `delete from the chat's own screen forgets its share copies, lock entry and draft`() = runTest {
        try {
            val c = chat()
            val done = CompletableDeferred<Unit>()
            c.vm.delete { done.complete(Unit) }
            // The share copies are cleared on the real IO dispatcher, so wait in real time, not virtual.
            withContext(Dispatchers.Default) { withTimeout(DONE_WAIT_MS) { done.await() } }

            assertFalse(c.copy.exists(), "its share copy is gone")
            assertFalse(c.lock.storedSettings().lockedChats.contains(c.id), "its lock entry is gone")
            assertNull(c.drafts.get(c.id))
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a delete that fails keeps the chat, says so and doesn't leave the screen`() = runTest {
        try {
            val c = chat()
            c.graph.database.failChatDelete = IllegalStateException("database is locked")
            val failed = backgroundScope.async { c.vm.deleteFailed.first() }
            var left = false
            c.vm.delete { left = true }
            withContext(Dispatchers.Default) { withTimeout(DONE_WAIT_MS) { failed.await() } }

            assertFalse(left, "the screen stays")
            assertNotNull(c.graph.conversations.get(c.id), "the chat is still there")
        } finally {
            host.clear()
        }
    }

    @Test
    fun `leaving the screen while the agent stops doesn't skip what goes with the chat`() = runTest {
        try {
            val c = chat()
            val release = CompletableDeferred<Unit>()
            c.graph.database.holdChatDelete = release
            c.vm.delete {}
            withContext(Dispatchers.Default) { withTimeout(DONE_WAIT_MS) { c.graph.database.chatDeleteEntered.await() } }
            // The screen goes mid-delete: its view model's scope is cancelled.
            host.clear()
            release.complete(Unit)

            withContext(Dispatchers.Default) { withTimeout(DONE_WAIT_MS) { while (!c.cleanedUp()) delay(POLL_MS) } }
            assertNull(c.graph.conversations.get(c.id))
        } finally {
            host.clear()
        }
    }

    private companion object {
        const val DONE_WAIT_MS = 10_000L
        const val POLL_MS = 20L
    }
}
