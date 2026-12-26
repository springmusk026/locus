package dev.locus.core.data.attention

import dev.locus.core.data.acp.ExternalAgentSession
import dev.locus.core.data.acp.ExternalItem
import dev.locus.core.data.acp.ExternalLauncher
import dev.locus.core.data.acp.ExternalPhase
import dev.locus.core.data.acp.FakeAcpAgent
import dev.locus.core.data.agent.UndoNote
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.AppLockStatus
import dev.locus.core.model.AppSettings
import dev.locus.core.model.CustomAgent
import dev.locus.core.model.LockSession
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reply on a finished notification reaches the chat it was shown for, once, or says it didn't (#975). */
@OptIn(ExperimentalCoroutinesApi::class)
class FinishedReplyTest {
    private val agent = CustomAgent("fake-agent", "Fake", "fake-acp")
    private val settings = AppSettings(providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id, customAgents = listOf(agent), autoTitle = false, suggestFollowUps = false)

    private val drafts = ChatDrafts(dir = null)

    private fun graph(scope: CoroutineScope, from: TestGraph? = null): TestGraph =
        (if (from == null) TestGraph(scope, settings) else TestGraph(scope, settings, root = from.root, database = from.database)).also { g ->
            g.externalAgents.launcher = ExternalLauncher { _, _, s: CoroutineScope -> FakeAcpAgent(s) }
        }

    private fun replies(g: TestGraph) = ChatReplies(g.runner, g.externalAgents, g.conversations, drafts)

    private suspend fun ExternalAgentSession.answered(times: Int) =
        state.first { s -> s.phase == ExternalPhase.Ready && s.transcript.items.count { it is ExternalItem.Agent } == times }

    private fun TestScope.process() = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))

    @Test
    fun `only the intent's data names the chat, and only words are sent`() {
        val data = FinishedReplyIntents.data("chat/1 #é")
        assertEquals("chat/1 #é" to "Go on", FinishedReplyIntents.reply(data, " Go on\n"))
        listOf(null, "", "  ").forEach { assertNull(FinishedReplyIntents.reply(data, it)) }
        assertNull(FinishedReplyIntents.reply("locus-notification://agent-reply/c1/2", "x"))
        assertNull(FinishedReplyIntents.reply("locus-notification://finished-reply/c1/2", "x"))
        assertNull(FinishedReplyIntents.reply(null, "x"))
    }

    @Test
    fun `a reply is the user's next message in that Locus chat only, also after Locus was closed`() = runTest {
        val first = process()
        val before = graph(first)
        val chat = before.conversations.create(ScriptedProvider.config.id).id
        val other = before.conversations.create(ScriptedProvider.config.id).id
        before.conversations.appendUserMessage(chat, "Hi")
        first.cancel()

        val g = graph(backgroundScope, before)
        g.script(ScriptedProvider.text("Shipped."))
        assertTrue(replies(g).send(chat, "Ship it"))
        g.runner.states.first { s -> s[chat]?.running == false && g.conversations.history(chat).any { it.role == Role.ASSISTANT } }
        assertEquals(1, g.conversations.history(chat).count { it.role == Role.USER && it.text == "Ship it" })
        assertTrue(g.conversations.history(other).isEmpty())
    }

    @Test
    fun `a reply starts a coding agent that was closed, and its agent stops again after the turn`() = runTest {
        val first = process()
        val before = graph(first)
        val chat = before.externalAgents.create(agent.id, projectId = null, hostId = null)
        val session = assertNotNull(before.externalAgents.show(chat))
        session.send("Hi")
        session.answered(1)
        before.externalAgents.left(chat)
        session.state.first { it.phase == ExternalPhase.Offline() }
        testScheduler.advanceTimeBy(5_000)
        first.cancel()

        val g = graph(backgroundScope, before)
        assertTrue(replies(g).send(chat, "Go on"))
        val again = assertNotNull(g.externalAgents.turns.first { chat in it }.let { g.externalAgents.transcript(chat) })
        assertEquals(1, again.items.count { it is ExternalItem.User && it.text == "Go on" })
        g.externalAgents.turns.first { t -> t[chat]?.second?.let { !it.working && !it.queued && !it.ready && it.problem == null } == true }
        val ended = assertNotNull(g.externalAgents.transcript(chat))
        assertEquals(listOf("Hi", "Go on"), ended.items.filterIsInstance<ExternalItem.User>().map { it.text })
        assertEquals(2, ended.items.count { it is ExternalItem.Agent })
    }

    @Test
    fun `a chat that is gone gets nothing, and the user is told`() = runTest {
        val g = graph(backgroundScope)
        assertFalse(replies(g).send("gone", "Hello?"))
        var end: ReplyEnd? = null
        replyFromNotification("gone", "Hello?", allowed = { true }, send = replies(g)::send, keep = replies(g)::keep, done = { end = it })
        assertEquals(ReplyEnd.GONE, end)
        assertNull(drafts.get("gone"))
    }

    @Test
    fun `a reply that wasn't sent waits in its chat's box, after what was typed there`() = runTest {
        val g = graph(backgroundScope)
        val dir = java.nio.file.Files.createTempDirectory("drafts").toFile()
        val kept = ChatDrafts(dir)
        val replies = ChatReplies(g.runner, g.externalAgents, g.conversations, kept)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        kept.set(chat, "Half a thought ")
        var end: ReplyEnd? = null
        replyFromNotification(chat, "Ship it", allowed = { false }, send = replies::send, keep = replies::keep, done = { end = it })
        assertEquals(ReplyEnd.KEPT, end)
        assertEquals("Half a thought\n\nShip it", kept.get(chat))
        assertEquals("Half a thought\n\nShip it", ChatDrafts(dir).get(chat), "also after Locus is closed")
        // The open chat's box gets it too, and it's no moved draft: no Undo.
        val arrival = assertNotNull(kept.take(chat))
        assertEquals("Ship it", arrival.text)
        assertFalse(arrival.moved)
        assertTrue(g.conversations.history(chat).isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun `a reply that isn't allowed, or whose send fails, is never sent and says so`() = runTest {
        val sent = mutableListOf<String>()
        val told = mutableListOf<ReplyEnd>()
        val kept = mutableListOf<String>()
        val keep: suspend (String, String) -> Boolean = { _, t -> kept += t; true }
        replyFromNotification("c", "a", allowed = { false }, send = { _, t -> sent += t; true }, keep = keep, done = { told += it })
        replyFromNotification("c", "b", allowed = { true }, send = { _, _ -> error("disk full") }, keep = keep, done = { told += it })
        replyFromNotification("c", "c", allowed = { true }, send = { _, t -> sent += t; true }, keep = keep, done = { told += it })
        assertEquals(listOf("c"), sent)
        assertEquals(listOf("a", "b"), kept)
        assertEquals(listOf(ReplyEnd.KEPT, ReplyEnd.KEPT, ReplyEnd.SENT), told)
    }

    @Test
    fun `a reply needs the phone unlocked, the chat not locked and the lock read`() = runTest {
        val off = AppLockStatus(AppLockSettings(), available = true, session = LockSession())
        val open = UnlockState(deviceLocked = false, lock = off, now = 0)
        suspend fun allowed(vararg states: UnlockState): Boolean {
            val queue = ArrayDeque(states.toList())
            return answerAllowed(AskButton.CHAT_REPLY, "c") { if (queue.size > 1) queue.removeFirst() else queue.first() }
        }
        assertTrue(allowed(open))
        assertTrue(allowed(open.copy(deviceLocked = true), open), "the keyguard was just going")
        assertFalse(allowed(open.copy(deviceLocked = true)))
        assertFalse(allowed(open.copy(lock = null)))
        assertFalse(allowed(open.copy(lock = off.copy(settings = AppLockSettings(lockedChats = setOf("c"))))))
        assertFalse(allowed(open.copy(lock = off.copy(settings = AppLockSettings(enabled = true)))))
    }

    @Test
    fun `a reply takes what the user undid along, once`() = runTest {
        val agents = mutableListOf<FakeAcpAgent>()
        val g = graph(backgroundScope)
        g.externalAgents.launcher = ExternalLauncher { _, _, s: CoroutineScope -> FakeAcpAgent(s).also { agents += it } }
        val chat = g.externalAgents.create(agent.id, projectId = null, hostId = null)
        g.changes.undoNotes.add(chat, UndoNote(listOf("a.md")))
        assertTrue(replies(g).send(chat, "Go on"))
        g.externalAgents.turns.first { t -> t[chat]?.second?.let { !it.working && !it.queued && !it.ready && it.problem == null } == true }
        val prompt = agents.flatMap { it.sent("session/prompt") }.single().toString()
        assertTrue("the user undid your changes to a.md" in prompt && "Go on" in prompt, prompt)
        assertNull(g.changes.undoNotes.take(chat))
    }

    @Test
    fun `a temporary chat's reply waits in its box and never on disk`() = runTest {
        val g = graph(backgroundScope)
        val dir = java.nio.file.Files.createTempDirectory("drafts").toFile()
        val kept = ChatDrafts(dir)
        val chat = g.conversations.create(ScriptedProvider.config.id, temporary = true).id
        assertTrue(ChatReplies(g.runner, g.externalAgents, g.conversations, kept).keep(chat, "Ship it"))
        assertEquals("Ship it", kept.get(chat))
        assertNull(ChatDrafts(dir).get(chat))
        assertTrue(dir.walk().none { it.isFile })
        dir.deleteRecursively()
    }
}
