package dev.locus.core.data.tasks

import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.ProposalEntity
import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Run-chat retention end to end (docs/design/scheduled-runs.md, "Run chats"): a run marks its chat as its task's and
 * prunes the task's old ones; what the user touched stays theirs; start-up prunes every task.
 */
class RunRetentionTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Fixture(val graph: TestGraph, chats: ConversationDao) {
        val cleared = mutableListOf<String>()
        val retention = RunRetention(
            chats, graph.database.scheduledTaskDao, graph.settingsRepository, graph.runner,
            ChatDeleter(graph.conversations, graph.runner, browser = null, drafts = null, external = null, appLock = null),
            ChatNotices { cleared += it },
        )
        val run = ScheduledRun(graph.tasks, graph.conversations, graph.settingsRepository, graph.runner, graph.secretResolver, graph.httpClient, graph.secrets, retention)

        private var stamp = 0L

        /**
         * Runs [task] once and returns its chat. Once it's done, its chat is stamped as made at a small, increasing
         * time: a fast test makes several in the same millisecond, and the next run's chat (made on the clock) is
         * newer than all of them, so the chats are ordered as runs are.
         */
        suspend fun go(task: String = TASK): String {
            assertEquals(ScheduledRun.Result.DONE, run.run(task, "w-$task", runNow = false, stopReason = { 0 }, notify = { _, _, _ -> }))
            val id = graph.database.scheduledTaskDao.get(task)!!.lastConversationId!!
            graph.database.conversationDao.get(id)?.let { graph.database.conversationDao.upsert(it.copy(createdAt = ++stamp)) }
            return id
        }

        fun runOf(id: String) = graph.database.conversationRows.firstOrNull { it.id == id }?.runOfTaskId

        fun exists(id: String) = graph.database.conversationRows.any { it.id == id }
    }

    private suspend fun TestScope.fixture(keep: Int = 2, chats: ((ConversationDao) -> ConversationDao)? = null): Fixture {
        val g = TestGraph(backgroundScope, settings)
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, null, null, null, keepRuns = keep))
        g.http = { request ->
            if (request.url.host == "llm.test") {
                respond(ScriptedProvider.text("No rain today."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        return Fixture(g, chats?.invoke(g.database.conversationDao) ?: g.database.conversationDao)
    }

    @Test
    fun `a run marks its chat as its task's and prunes all but the newest`() = runTest {
        val f = fixture(keep = 2)
        val chats = List(4) { f.go() }
        chats.forEach { if (f.exists(it)) assertEquals(TASK, f.runOf(it)) }
        assertEquals(listOf(false, false, true, true), chats.map(f::exists))
        // Deleted the way the chat list deletes: messages and task records with it, notices taken down.
        assertTrue(f.graph.database.messageRows.none { it.conversationId == chats[0] || it.conversationId == chats[1] })
        assertTrue(f.graph.database.taskRunRows.none { it.conversationId == chats[0] })
        assertEquals(setOf(chats[0], chats[1]), f.cleared.toSet())
        // The run's own title and prompt don't make it the user's.
        val kept = f.graph.database.conversationRows.single { it.id == chats[3] }
        assertTrue(kept.title.startsWith("Scheduled: Weather · "), kept.title)
    }

    @Test
    fun `chats the user touched are kept and don't count`() = runTest {
        val f = fixture(keep = 2)
        val g = f.graph
        // Pinned, locked, replied in (as an older version left them, still marked), and one waiting in Needs you.
        val pinned = f.go().also { g.database.conversationDao.setPinned(it, true) }
        val locked = f.go().also { id -> g.settingsRepository.setAppLock { it.copy(lockedChats = it.lockedChats + id) } }
        val replied = f.go().also { id ->
            g.database.messageDao.insert(
                dev.locus.core.database.MessageEntity(id = "reply", conversationId = id, role = "USER", partsJson = "[]", createdAt = 1, format = null, rawPayload = null, searchText = "Thanks, and tomorrow?"),
            )
        }
        val waiting = f.go().also { g.database.proposalDao.insert(proposal(it)) }
        val untouched = List(3) { f.go() }
        listOf(pinned, locked, replied, waiting).forEach { assertTrue(f.exists(it), it) }
        assertEquals(listOf(false, true, true), untouched.map(f::exists))

        // Once the proposal is decided, the chat counts again, as the oldest: it goes at the next run.
        g.database.proposalDao.decline("p-$waiting", 1)
        f.go()
        assertTrue(!f.exists(waiting))
        listOf(pinned, locked, replied).forEach { assertTrue(f.exists(it), it) }
    }

    @Test
    fun `pinning, renaming, sending or locking makes a run chat the user's`() = runTest {
        val f = fixture(keep = 0)
        val g = f.graph
        val pin = f.go()
        val rename = f.go()
        val send = f.go()
        val telegram = f.go()
        val untouched = f.go()
        g.conversations.setPinned(pin, true)
        g.conversations.rename(rename, "Rain plans")
        g.conversations.appendUserMessage(send, "Thanks, and tomorrow?")
        // Through the runner, as the chat's composer, Telegram and voice send.
        g.runner.sendRemote(telegram, "And the weekend?", dev.locus.core.model.ModeNote.telegram())
        withContext(Dispatchers.Default) { withTimeout(10_000) { g.database.conversationDao.observe(telegram).first { it?.runOfTaskId == null } } }
        listOf(pin, rename, send, telegram).forEach { assertNull(f.runOf(it), it) }
        assertEquals(TASK, f.runOf(untouched))
        // An automatic title isn't the user's rename.
        assertTrue(g.conversations.renameIf(untouched, g.conversations.get(untouched)!!.title, "Rain today"))
        assertEquals(TASK, f.runOf(untouched))
        g.conversations.detachRun(untouched)
        assertNull(f.runOf(untouched))
    }

    @Test
    fun `All keeps every run chat, and a chat a run writes to now is never deleted`() = runTest {
        val f = fixture(keep = 0)
        val chats = List(4) { f.go() }
        assertTrue(chats.all(f::exists))
        val g = f.graph
        g.database.scheduledTaskDao.setKeepRuns(TASK, 1)
        // A run of the task has claimed it and named the oldest chat (a stand-in for one going now).
        assertNotNull(g.database.scheduledTaskDao.claimRun(TASK, "w-now", System.currentTimeMillis(), 0))
        g.database.scheduledTaskDao.setRunConversation(TASK, "w-now", chats[0])
        assertEquals(2, f.retention.prune(TASK))
        assertEquals(listOf(true, false, false, true), chats.map(f::exists))
    }

    @Test
    fun `start-up prunes every task, and a deleted task's chats stay`() = runTest {
        val f = fixture(keep = 0)
        val g = f.graph
        g.database.scheduledTaskDao.upsert(ScheduledTaskEntity("gone", "News", "Any news?", 60, true, 0, null, null, null, keepRuns = 0))
        val weather = List(3) { f.go() }
        val news = List(2) { f.go("gone") }
        g.database.scheduledTaskDao.setKeepRuns(TASK, 1)
        g.tasks.delete("gone")
        assertEquals(2, f.retention.pruneAll())
        assertEquals(listOf(false, false, true), weather.map(f::exists))
        assertTrue(news.all(f::exists))
        assertEquals(0, f.retention.prune("gone"))
    }

    @Test
    fun `a failing prune never fails the run`() = runTest {
        val f = fixture(keep = 1) { dao -> object : ConversationDao by dao { override suspend fun runChats(taskId: String) = error("disk I/O error") } }
        val chats = List(2) { f.go() }
        assertTrue(chats.all(f::exists))
        assertEquals(dev.locus.core.model.TaskRunOutcome.DONE.name, f.graph.database.scheduledTaskDao.get(TASK)!!.lastOutcome)
    }

    @Test
    fun `the task sheet's choice is saved with the task`() = runTest {
        val f = fixture()
        val id = f.graph.tasks.create("News", "Any news?", 60, keepRuns = 200)
        assertEquals(200, f.graph.tasks.tasks.first().first { it.id == id }.keepRuns)
        assertTrue(f.graph.tasks.update(id, "News", "Any news?", 60, dev.locus.core.model.TaskConditions(), keepRuns = KeepRuns.ALL))
        assertEquals(0, f.graph.database.scheduledTaskDao.get(id)!!.keepRuns)
        // An edit that doesn't say leaves it.
        assertTrue(f.graph.tasks.update(id, "News", "Any news today?", 60, dev.locus.core.model.TaskConditions()))
        assertEquals(0, f.graph.database.scheduledTaskDao.get(id)!!.keepRuns)
    }

    private fun proposal(chat: String) = ProposalEntity(
        id = "p-$chat", conversationId = chat, taskId = TASK, source = "Weather", callId = "call-$chat", toolName = "email_send",
        argumentsJson = "{}", summary = "Send an email", reason = null, flags = "", taintSources = "", previewJson = null,
        createdAt = 1, expiresAt = Long.MAX_VALUE, status = "PENDING",
    )

    private companion object {
        const val TASK = "t"
    }
}
