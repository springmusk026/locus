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

    private class Fixture(val graph: TestGraph, chats: ConversationDao, scope: kotlinx.coroutines.CoroutineScope) {
        val cleared: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
        val drafts = dev.locus.core.data.repository.ChatDrafts(null)
        val retention = RunRetention(
            chats, graph.database.scheduledTaskDao, graph.settingsRepository, graph.runner,
            ChatDeleter(graph.conversations, graph.runner, browser = null, drafts = drafts, external = null, appLock = null),
            ChatNotices { cleared += it },
            drafts,
            scope,
        ).also { it.onScreen = { shown } }

        /** The chats "on screen". */
        @Volatile var shown: Set<String> = emptySet()

        /** The retention of a new process over the same database. */
        fun restarted(checked: RunChatsChecked, chats: ConversationDao = graph.database.conversationDao) = RunRetention(
            chats, graph.database.scheduledTaskDao, graph.settingsRepository, graph.runner,
            ChatDeleter(graph.conversations, graph.runner, browser = null, drafts = null, external = null, appLock = null),
            notices = null, drafts = null, scope = graph.scope, checked = checked,
        )
        val run = ScheduledRun(graph.tasks, graph.conversations, graph.settingsRepository, graph.runner, graph.secrets, retention)

        private var stamp = 0L

        /**
         * Runs [task] once and returns its chat. Once it's done, its chat is stamped as made at a small, increasing
         * time: a fast test makes several in the same millisecond, and the next run's chat (made on the clock) is
         * newer than all of them, so the chats are ordered as runs are.
         */
        suspend fun go(task: String = TASK, settle: Boolean = true): String {
            assertEquals(ScheduledRun.Result.DONE, run.run(task, "w-$task", runNow = false, stopReason = { 0 }, notify = { _, _, _ -> }))
            // The prune runs on the app's scope, after the worker returned.
            if (settle) withContext(Dispatchers.Default) { withTimeout(10_000) { retention.settle() } }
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
        return Fixture(g, chats?.invoke(g.database.conversationDao) ?: g.database.conversationDao, backgroundScope)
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
    fun `a chat from before the link whose date the user replaced stays`() = runTest {
        val f = fixture(keep = 1)
        // As the upgrade to v25 leaves it: tied to the task by how its title starts.
        val renamed = f.go().also { id -> f.graph.database.conversationDao.get(id)!!.let { f.graph.database.conversationDao.upsert(it.copy(title = "Scheduled: Weather · notes to keep")) } }
        val untouched = List(2) { f.go() }
        assertTrue(f.exists(renamed))
        assertEquals(listOf(false, true), untouched.map(f::exists))
        f.retention.pruneAll()
        assertTrue(f.exists(renamed))
    }

    @Test
    fun `a chat with an automatic title is still its run's and goes`() = runTest {
        val f = fixture(keep = 1)
        val titled = f.go().also { id -> assertTrue(f.graph.conversations.renameIf(id, f.graph.conversations.get(id)!!.title, "Rain today")) }
        val later = f.go()
        assertEquals(listOf(false, true), listOf(titled, later).map(f::exists))
    }

    /** #856: as the upgrade to v25 leaves a phone, already linked, whatever version it had since. */
    @Test
    fun `chats the user renamed in part are given back before the first prune, once, and don't count`() = runTest {
        val f = fixture(keep = 0)
        val chats = List(5) { f.go() }
        val dao = f.graph.database.conversationDao
        val date = dao.get(chats[0])!!.title.substringAfterLast(" · ")
        dao.rename(chats[0], "Scheduled: Weather · notes to keep")
        // The date is still there: only the exact title gives it away.
        dao.rename(chats[3], "Scheduled: Weather · umbrella · $date")
        dao.rename(chats[4], "Scheduled: Weather · $date (2)")
        f.graph.database.scheduledTaskDao.setKeepRuns(TASK, 1)
        // The next start: a new process, with nothing checked yet.
        val marker = java.io.File(f.graph.context.noBackupFilesDir, dev.locus.core.data.backup.PendingRestore.RUN_CHATS_CHECKED_FILE)
        val started = f.restarted(RunChatsChecked(marker))
        assertEquals(1, started.pruneAll())
        assertEquals(listOf(true, false, true, true, true), chats.map(f::exists))
        assertEquals(listOf(null, TASK, null, null), listOf(0, 2, 3, 4).map { f.runOf(chats[it]) })
        assertTrue(marker.isFile)

        // Checked once: a task renamed later keeps pruning the chats its runs named before.
        val task = f.graph.database.scheduledTaskDao.get(TASK)!!
        f.graph.database.scheduledTaskDao.upsert(task.copy(title = "Rain", lastConversationId = null))
        assertEquals(0, f.restarted(RunChatsChecked(marker)).pruneAll())
        assertEquals(TASK, f.runOf(chats[2]))
        // Again without the marker (a restored database): safe, it only gives back.
        assertEquals(0, f.restarted(RunChatsChecked(null)).pruneAll())
        assertNull(f.runOf(chats[2]))
        assertTrue(f.exists(chats[2]))
    }

    @Test
    fun `nothing is deleted when the renamed chats can't be checked`() = runTest {
        val f = fixture(keep = 0)
        val chats = List(3) { f.go() }
        f.graph.database.scheduledTaskDao.setKeepRuns(TASK, 1)
        val broken = object : ConversationDao by f.graph.database.conversationDao { override suspend fun linkedRuns() = error("disk I/O error") }
        val checked = RunChatsChecked(null)
        assertTrue(runCatching { f.restarted(checked, broken).pruneAll() }.isFailure)
        assertTrue(chats.all(f::exists))
        assertTrue(!checked.done(), "tried again")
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

    @Test
    fun `a chat with an unsent draft or on screen is kept`() = runTest {
        val f = fixture(keep = 1)
        val drafted = f.go().also { f.drafts.set(it, "Ask about the weekend too") }
        val open = f.go().also { f.shown = setOf(it) }
        val chats = List(2) { f.go() }
        // The draft makes it the user's: kept and not counted. The open one isn't deleted under the user, but counts.
        assertTrue(f.exists(drafted) && f.exists(open))
        assertEquals(listOf(false, true), chats.map(f::exists))
        // Closed again (and a blank draft is none): they go at the next run.
        f.drafts.set(drafted, " ")
        f.shown = emptySet()
        val last = f.go()
        assertEquals(listOf(false, false, true), listOf(drafted, open, last).map(f::exists))
    }

    @Test
    fun `the prune runs after the worker returned, never inside it`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reading = kotlinx.coroutines.CompletableDeferred<Unit>()
        val f = fixture(keep = 1) { dao ->
            object : ConversationDao by dao {
                override suspend fun runChats(taskId: String): List<dev.locus.core.database.RunChatRow> {
                    reading.complete(Unit)
                    gate.await()
                    return dao.runChats(taskId)
                }
            }
        }
        val first = f.go(settle = false)
        // The worker is done with its prune still waiting: a stop of the worker can't land in it.
        withContext(Dispatchers.Default) { withTimeout(10_000) { reading.await() } }
        val task = f.graph.database.scheduledTaskDao.get(TASK)!!
        assertEquals(dev.locus.core.model.TaskRunOutcome.DONE.name, task.lastOutcome)
        assertNull(task.runWorkId)
        // A second run while the first prune waits: prunes go one at a time, and neither run waits for them.
        val second = f.go(settle = false)
        gate.complete(Unit)
        withContext(Dispatchers.Default) { withTimeout(10_000) { f.retention.settle() } }
        assertEquals(listOf(false, true), listOf(first, second).map(f::exists))
    }

    @Test
    fun `a chat touched between the list and the delete stays`() = runTest {
        lateinit var g: TestGraph
        val f = fixture(keep = 0) { dao ->
            object : ConversationDao by dao {
                override suspend fun runChats(taskId: String) = dao.runChats(taskId).also { rows ->
                    // The user replies in the oldest one right after retention read the list.
                    rows.lastOrNull()?.let { g.conversations.appendUserMessage(it.id, "Thanks, and tomorrow?", ownRun = true) }
                }
            }
        }
        g = f.graph
        val chats = List(3) { f.go() }
        g.database.scheduledTaskDao.setKeepRuns(TASK, 1)
        assertEquals(1, f.retention.prune(TASK))
        // The oldest has the user's reply now (counted in the delete's own check): it stays; the middle one goes.
        assertEquals(listOf(true, false, true), chats.map(f::exists))
    }

    /** Points the task's last result at [chat], as a no-news run leaves it (it doesn't replace an unread result). */
    private suspend fun Fixture.lastResultIs(chat: String) {
        val dao = graph.database.scheduledTaskDao
        dao.upsert(dao.get(TASK)!!.copy(lastConversationId = chat))
    }

    @Test
    fun `the chat of an unread result survives later quiet runs, the untouched extras go`() = runTest {
        val f = fixture(keep = 0)
        val unread = f.go()
        val quiet = List(3) { f.go() }
        // Quiet runs don't replace the unread result: the task still points at the first chat.
        f.lastResultIs(unread)
        f.graph.database.scheduledTaskDao.setKeepRuns(TASK, 1)
        assertEquals(2, f.retention.prune(TASK))
        assertEquals(listOf(true, false, false, true), (listOf(unread) + quiet).map(f::exists))
    }

    @Test
    fun `a proposal Needs you still shows keeps its chat, a settled or dismissed one doesn't`() = runTest {
        val f = fixture(keep = 0)
        val shown = listOf("FAILED", "INTERRUPTED", "STALE").map { status -> status to f.go() }
        val gone = listOf("DONE", "DECLINED", "DISMISSED").map { status -> status to f.go() }
        val newest = f.go()
        (shown + gone).forEach { (status, chat) ->
            val base = proposal(chat)
            f.graph.database.proposalDao.insert(if (status == "DISMISSED") base.copy(status = "FAILED", dismissed = true) else base.copy(status = status))
        }
        f.graph.database.scheduledTaskDao.setKeepRuns(TASK, 1)
        assertEquals(3, f.retention.prune(TASK))
        assertEquals(listOf(true, true, true), shown.map { f.exists(it.second) })
        assertEquals(listOf(false, false, false), gone.map { f.exists(it.second) })
        assertTrue(f.exists(newest))
    }

    @Test
    fun `a chat that became a task's last result after the list was read stays`() = runTest {
        lateinit var f: Fixture
        val f0 = fixture(keep = 0) { dao ->
            object : ConversationDao by dao {
                override suspend fun runChats(taskId: String) = dao.runChats(taskId).also { rows ->
                    // A run records the oldest chat as the task's last result right after retention read the list.
                    rows.lastOrNull()?.let { f.lastResultIs(it.id) }
                }
            }
        }
        f = f0
        val chats = List(3) { f.go() }
        f.graph.database.scheduledTaskDao.setKeepRuns(TASK, 1)
        assertEquals(1, f.retention.prune(TASK))
        assertEquals(listOf(true, false, true), chats.map(f::exists))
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
