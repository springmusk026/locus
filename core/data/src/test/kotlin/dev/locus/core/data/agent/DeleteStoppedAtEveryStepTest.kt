package dev.locus.core.data.agent

import dev.locus.core.browser.PageRecord
import dev.locus.core.data.acp.ExternalQueueStore
import dev.locus.core.data.acp.ExternalQueued
import dev.locus.core.data.acp.KeptRun
import dev.locus.core.data.acp.KeptStore
import dev.locus.core.data.attention.ChatNotices
import dev.locus.core.data.export.ShareCopies
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.repository.ChangeHistory
import dev.locus.core.data.repository.ChangeRepository
import dev.locus.core.data.repository.ChatDeleteNotes
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.data.repository.FileEdit
import dev.locus.core.data.repository.QuoteDrafts
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.BackupUse
import dev.locus.core.model.CompareTurn
import dev.locus.core.model.Message
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Part
import dev.locus.core.model.QuotedPassage
import dev.locus.core.model.RememberedApproval
import dev.locus.core.model.Role
import dev.locus.core.model.UsageSource
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.Steps
import dev.locus.core.testing.Stop
import dev.locus.core.testing.TestProcess
import dev.locus.core.testing.everyStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The delete a staged chat ends in ([dev.locus.core.data.repository.ChatDeleter]), on the real database, stopped at
 * every write. Whenever it stops, the chat is there whole or gone whole, with its helper's chat, tracked changes, task
 * records and side requests, and once the app has started again nothing kept beside a chat that is gone is left, in the
 * settings or in any file, while another chat keeps all of its own. The undo window around it, and who deletes again
 * after a restart, is `StagedDeleteStoppedAtEveryStepTest` in `:feature:chat` (docs/TESTING.md, "Stopped at every step").
 */
class DeleteStoppedAtEveryStepTest {
    @Test
    fun `an idle chat with a helper, a waiting message, approvals and a backup choice`() {
        everyStep(expected = DELETE_STEPS) { steps -> attempt(steps, running = false) }
    }

    @Test
    fun `a chat whose task is running`() {
        everyStep(expected = DELETE_STEPS + "TaskRunDao.finish") { steps -> attempt(steps, running = true) }
    }

    @Test
    fun `the clean-up after a restart, stopped in its turn`() {
        everyStep(expected = setOf("settings.updateData", "draft file", "delete note"), ways = listOf(Stop.KILLED, Stop.FAILED)) { steps ->
            // The process dies on its first write once the rows are gone.
            val first = Steps(RIGHT_AFTER_THE_ROWS)
            runTest(timeout = StoppedRuns.HANGS) {
                StoppedRuns(this, first).use { app ->
                    app.finishesDeletesAtStart()
                    val kept = app.fullChat("kept")
                    val chat = app.fullChat("deleted")
                    val others = app.beside(kept)
                    app.delete(chat, first)
                    app.settle()
                    assertEquals("settings.updateData", first.stopped, "after ${first.taken}")
                    app.restart(steps)
                    app.restart()
                    assertTrue(app.rowsOf(chat).values.all { it == 0 })
                    app.checkLeftovers(chat, kept, others)
                }
            }
        }
    }

    @Test
    fun `a temporary chat with a long output it saved`() {
        everyStep(expected = setOf("ConversationDao.deleteTemporary", "settings.updateData", "delete note")) { steps ->
            runTest(timeout = StoppedRuns.HANGS) {
                StoppedRuns(this, steps).use { app ->
                    app.finishesDeletesAtStart()
                    val kept = app.fullChat("kept")
                    val others = app.beside(kept)
                    val graph = app.now.graph
                    val output = "20261101-142233-3fa-web_read.log"
                    val chat = app.inApp { graph.conversations.create(ScriptedProvider.config.id, temporary = true).id }
                    app.inApp {
                        graph.conversations.append(Message("m-temp", chat, Role.TOOL, listOf(Part.ToolResult("c", "web_read", "Full output: .locus/out/$output")), 1))
                        app.keepBeside(chat, "deleted")
                    }
                    File(graph.workspace.base, ".locus/out/$output").apply { parentFile.mkdirs() }.writeText("long")
                    val job = app.now.scope.launch(start = CoroutineStart.LAZY) { graph.temporaryChats.delete(chat) }
                    steps.onCancel = { job.cancel() }
                    steps.arm()
                    job.start()
                    app.settle()
                    app.restart()
                    assertEquals(null, app.now.stored.conversationDao.get(chat))
                    assertEquals(false, File(app.now.graph.workspace.base, ".locus/out/$output").exists(), "its long output")
                    app.checkLeftovers(chat, kept, others)
                }
            }
        }
    }

    @Test
    fun `a coding agent's chat that was Locus's before, with a helper`() {
        everyStep(expected = setOf("ConversationDao.deleteTree", "settings.updateData", "delete note")) { steps ->
            runTest(timeout = StoppedRuns.HANGS) {
                StoppedRuns(this, steps).use { app ->
                    app.finishesDeletesAtStart()
                    val kept = app.fullChat("kept")
                    val others = app.beside(kept)
                    val graph = app.now.graph
                    val chat = app.inApp { graph.externalAgents.create("claude-acp", projectId = null, hostId = null) }
                    app.inApp {
                        graph.conversations.createHelper("helper-deleted", chat, "call_9", "explore", "Helper", ScriptedProvider.config.id, null, "")
                        app.keepBeside(chat, "deleted")
                        app.keepBeside("helper-deleted", "deleted-helper")
                        ExternalQueueStore(File(graph.root, "external-queue")).save(chat, listOf(ExternalQueued("q", "next", 1)))
                        KeptStore(File(graph.root, "kept-agents")).save(chat, 1, KeptRun("run"))
                    }
                    // As a save that Android cut short, or a file set aside, would leave them.
                    for (name in listOf("external-queue/$chat.json", "kept-agents/$chat.json")) {
                        for (suffix in listOf(".tmp", ".corrupt")) File(graph.root, name + suffix).writeText("unsent")
                    }
                    File(graph.root, "agent-full-texts/$chat/a1.txt").apply { parentFile.mkdirs() }.writeText("long")
                    val job = app.delete(chat, steps, external = true)
                    app.settleFiles(job)
                    app.restart()
                    app.settleFiles()
                    if (app.now.stored.conversationDao.get(chat) != null) {
                        app.inApp { app.now.deleter().delete(chat, external = true) }
                    }
                    assertEquals(null, app.now.stored.conversationDao.get("helper-deleted"), "its helper")
                    app.checkLeftovers(chat, kept, others)
                }
            }
        }
    }

    private fun attempt(steps: Steps, running: Boolean) = runTest(timeout = StoppedRuns.HANGS) {
        StoppedRuns(this, steps).use { app ->
            app.finishesDeletesAtStart()
            val kept = app.fullChat("kept")
            val chat = app.fullChat("deleted")
            val before = app.rowsOf(chat)
            assertTrue(before.values.all { it > 0 }, "the chat hasn't something of everything: $before")
            val others = app.rowsOf(kept)
            val besideOther = app.beside(kept)
            val besideChat = app.beside(chat)
            assertTrue(besideChat.size >= KINDS_BESIDE, "nothing much is kept beside the chat: $besideChat")

            if (running) {
                // Deleted as the model is asked again: the run is stopped first.
                app.onRequest = { app.onRequest = {}; app.delete(chat, steps) }
                app.runner.send(chat, "one more")
            } else {
                app.delete(chat, steps)
            }
            app.settle()
            if (steps.alive) app.checkWhole(chat, before, running)
            app.restart()

            app.checkWhole(chat, before, running)
            assertEquals(others, app.rowsOf(kept), "the other chat changed")
            // As the app does: a chat that is still listed can be deleted again, one that is gone nobody deletes twice.
            if (app.rowsOf(chat).values.any { it > 0 }) {
                // A message sent since is a new place in the chat: a half-written reply from before it goes.
                val stays = if (running) besideChat.filterNot { it.endsWith("${HalfReplies.DIR}/$chat.json") }.toSet() else besideChat
                // The restart notes what it found in a chat left unfinished; gone with the chat, below.
                assertEquals(stays, app.beside(chat) - "no-backup/${RecoveredChats.FILE}", "the chat is still there, and something kept beside it isn't")
                app.inApp { app.now.deleter().delete(chat, external = false) }
            }
            app.settle()
            assertTrue(app.rowsOf(chat).values.all { it == 0 }, "deleted again, and still there: ${app.rowsOf(chat)}")
            app.checkLeftovers(chat, kept, besideOther)
            assertEquals(others, app.rowsOf(kept), "the other chat changed")
            app.checkWrites()
        }
    }

    /** What the app keeps beside each chat, as this process has it. */
    private class Beside(process: TestProcess) {
        private val graph = process.graph
        private val noBackup = graph.context.noBackupFilesDir
        private val steps = process.steps
        val drafts = ChatDrafts(File(noBackup, ChatDrafts.DIR)) { steps.background("draft file", it::run) }
        val quotes = QuoteDrafts(File(noBackup, QuoteDrafts.DIR)) { steps.background("quotes file", it::run) }
        val lock = AppLock.forTest(graph.settingsRepository, { true }, process.scope)
        /** Ahead of the files' times: no copy is young enough for another app to be reading it. */
        val copies = ShareCopies({ graph.context.cacheDir }, { emptyList() }, { System.currentTimeMillis() + 2 * ShareCopies.READ_GRACE_MS }, graph.io, process.scope)
        val history = ChangeHistory(File(noBackup, "change-history"))
        val notices = mutableSetOf<String>()
        val deleter = graph.chatDeleter(
            drafts, quotes, lock, copies, ChatNotices { notices += it },
            ChangeRepository(process.stored.fileChangeDao, graph.workspace, graph.fileReads, graph.io, history), graph.externalAgents,
        )

        init {
            graph.temporaryChatDeleter = deleter
        }
    }

    private val processes = HashMap<TestProcess, Beside>()

    private val TestProcess.beside: Beside get() = processes.getOrPut(this) { Beside(this) }

    private fun TestProcess.deleter() = beside.deleter

    /** As `LocusStartup` does. */
    private fun StoppedRuns.finishesDeletesAtStart() {
        atStart = { it.deleter().finishCutShort() }
    }

    /** [StoppedRuns.settle], and real time for a coding agent's files, which go on a real thread. */
    private suspend fun StoppedRuns.settleFiles(delete: Job? = null) {
        settle()
        val notes = File(now.graph.context.noBackupFilesDir, ChatDeleteNotes.DIR)
        var looks = 0
        // A delete that failed or was cancelled leaves its note for the next start, so the note says nothing more here.
        fun underWay() = delete?.isCompleted?.not() ?: !notes.list().isNullOrEmpty()
        while (now.steps.alive && underWay() && looks++ < REAL_LOOKS) {
            withContext(Dispatchers.Default) { delay(REAL_LOOK_MS) }
            delay(1_000)
        }
    }

    /** Deletes [chat] on the application scope, as the chat list does; a [Stop.CANCELLED] cancels that delete. */
    private fun StoppedRuns.delete(chat: String, steps: Steps, external: Boolean = false): Job {
        val job = now.scope.launch {
            // A failure leaves the chat listed (StagedChatDeletes.deleteNow).
            runCatching { now.deleter().delete(chat, external) }.onFailure { if (it is CancellationException) throw it }
        }
        steps.onCancel = { job.cancel() }
        steps.arm()
        return job
    }

    /** A chat that has something of everything a delete must take: a finished task that wrote a file, a helper chat with its own messages, a waiting message. */
    private suspend fun StoppedRuns.fullChat(title: String): String {
        val graph = now.graph
        // The model writes its three files once per chat; the count is about runs, not this preparation.
        val chat = inApp { graph.conversations.create(ScriptedProvider.config.id).id }
        runner.send(chat, title)
        settle()
        inApp {
            val helper = graph.conversations.createHelper("helper-$title", chat, "call_1", "explore", "Helper", ScriptedProvider.config.id, null, "").id
            graph.conversations.append(Message("m-$title", helper, Role.USER, listOf(Part.Text("look around")), 1))
            graph.usage.record(UsageSource.TITLE, chat, ScriptedProvider.config.id, "test-model", dev.locus.core.model.TokenUsage(1, 1), 1)
            keepBeside(chat, title)
            keepBeside(helper, "$title-helper")
            now.stored.fileChangeDao.turnsNewestFirst(chat).forEach { now.beside.history.append(it, FileEdit("one.md", "c", "write_file", 1, diff = "+$chat")) }
        }
        // The next chat's task writes them anew, so it has changes of its own to track.
        now.graph.root.walkTopDown().filter { it.name in StoppedRuns.FILES.values }.toList().forEach(File::delete)
        written.clear()
        return chat
    }

    /** Something of each kind the app keeps for [chat] outside its rows. */
    private suspend fun StoppedRuns.keepBeside(chat: String, title: String) {
        val graph = now.graph
        val settings = graph.settingsRepository
        settings.addRememberedApproval(RememberedApproval("rule-$title", "write_file", ApprovalScopeKind.entries.first(), title, conversationId = chat, createdAt = 1))
        settings.setChatBackupUse(chat, BackupUse.entries.last())
        settings.setReplyHidden(chat, "reply", hidden = true)
        settings.recordCompare(CompareTurn(chat, "m", ModelRef("p", "a"), ModelRef("p", "b")))
        now.beside.lock.setChatLocked(chat, true)
        now.beside.drafts.set(chat, "unsent in $title")
        now.beside.quotes.set(chat, listOf(QuotedPassage("q", "quoted in $title")))
        graph.browserPages.save(chat, "call", PageRecord("https://example.com", title, 1, "page"))
        File(now.beside.copies.dir(chat), "chat.md").writeText(title)
        val noBackup = graph.context.noBackupFilesDir
        for (folder in listOf("queued", "parked")) File(noBackup, "$folder/$chat.json.corrupt").apply { parentFile.mkdirs() }.writeText(title)
        // As a run that was killed leaves it.
        val leaf = graph.conversations.history(chat).lastOrNull()?.id ?: "none"
        HalfReplies(File(noBackup, HalfReplies.DIR)).save(SavedHalfReply(chat, leaf, "half a reply in $title"))
    }

    /** Everything beside the rows that names [chat] or its helper: settings, and files by their name, folder or content. */
    private suspend fun StoppedRuns.beside(chat: String): Set<String> {
        val ids = now.stored.conversationDao.tree(chat).ifEmpty { listOf(chat) }
        val s = now.graph.settingsStore.value
        val settings = ids.flatMap { id ->
            listOfNotNull(
                "approval of $id".takeIf { s.rememberedApprovals.any { it.conversationId == id } },
                "backup choice of $id".takeIf { id in s.chatBackupUse },
                "hidden reply of $id".takeIf { s.hiddenReplies.any { id in it } },
                "mute of $id".takeIf { id in s.mutedChats },
                "left out of $id".takeIf { id in s.leftOut },
                "comparison of $id".takeIf { s.compareTurns.any { it.conversationId == id } },
                "lock of $id".takeIf { id in s.appLock.lockedChats },
            )
        }
        val root = now.graph.root
        val files = root.walkTopDown().filter { it.isFile && "databases" !in it.path }
            .filter { f -> ids.any { it in f.relativeTo(root).path || it in f.readText() } }
        return settings.toSet() + files.map { it.relativeTo(root).path }
    }

    /** How many rows of each kind [chat] has, its helper's chat included. */
    private suspend fun StoppedRuns.rowsOf(chat: String): Map<String, Int> {
        val dao = now.stored
        val helper = "helper-" + if (dao.conversationDao.get("helper-deleted")?.parentConversationId == chat) "deleted" else "kept"
        val mine = dao.conversationDao.get(helper)?.takeIf { it.parentConversationId == chat }
        return mapOf(
            "chat" to if (dao.conversationDao.get(chat) != null) 1 else 0,
            "messages" to dao.messageDao.tree(chat).size,
            "helper" to if (mine != null) 1 else 0,
            "helper's messages" to if (mine != null) dao.messageDao.tree(helper).size else 0,
            "task records" to dao.taskRunDao.all(chat).size,
            "tracked changes" to dao.fileChangeDao.turnsNewestFirst(chat).size,
        )
    }

    /** [chat] has all it had, or nothing. A running task may have added to it before it stopped. */
    private suspend fun StoppedRuns.checkWhole(chat: String, before: Map<String, Int>, ran: Boolean) {
        val rows = rowsOf(chat)
        if (rows.values.all { it == 0 }) return
        rows.forEach { (kind, n) -> assertTrue(if (ran) n >= before.getValue(kind) else n == before.getValue(kind), "half deleted, $kind: $rows, before: $before") }
        val history = history(chat)
        assertEquals(history.flatMap { it.toolCalls }.size, history.flatMap { it.toolResults }.size, "a call without its answer")
        assertNotNull(now.stored.conversationDao.get(chat)?.title)
    }

    /** Nothing outside the rows names [chat] or its helper any more, and [others], what [kept] had beside it, is still there. */
    private suspend fun StoppedRuns.checkLeftovers(chat: String, kept: String, others: Set<String>) {
        assertEquals(emptySet(), beside(chat) + beside("helper-deleted"), "left of the deleted chat")
        assertEquals(others, beside(kept), "the other chat's")
        val notes = File(now.graph.context.noBackupFilesDir, ChatDeleteNotes.DIR).list().orEmpty().toList()
        assertEquals(emptyList(), notes, "a delete still under way")
    }

    private companion object {
        val DELETE_STEPS = setOf("queued messages file", "delete note", "ConversationDao.deleteTree", "settings.updateData", "draft file", "quotes file")

        /** The queue's file, the note, the rows, then this one. */
        const val RIGHT_AFTER_THE_ROWS = 4

        /** Kinds of things [keepBeside] keeps, for a chat and its helper. */
        const val KINDS_BESIDE = 20

        const val REAL_LOOKS = 200
        const val REAL_LOOK_MS = 10L
    }
}
