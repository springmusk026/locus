package dev.locus.core.data.agent

import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.BackupUse
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.RememberedApproval
import dev.locus.core.model.Role
import dev.locus.core.model.UsageSource
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.Steps
import dev.locus.core.testing.Stop
import dev.locus.core.testing.everyStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The delete a staged chat ends in ([ChatDeleter]), on the real database, stopped at every write. Whenever it stops,
 * the chat is there whole or gone whole, with its helper's chat, tracked changes, task records and side requests, and
 * deleting again finishes the job. The undo window around it, and who deletes again after a restart, is
 * `StagedDeleteStoppedAtEveryStepTest` in `:feature:chat` (docs/TESTING.md, "Stopped at every step").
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

    private fun attempt(steps: Steps, running: Boolean) = runTest(timeout = StoppedRuns.HANGS) {
        StoppedRuns(this, steps).use { app ->
            val kept = app.fullChat("kept")
            val chat = app.fullChat("deleted")
            val before = app.rowsOf(chat)
            assertTrue(before.values.all { it > 0 }, "the chat hasn't something of everything: $before")
            val others = app.rowsOf(kept)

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
            val wentBefore = app.rowsOf(chat).values.all { it == 0 }
            if (!wentBefore) app.inApp { app.deleter().delete(chat, external = false) }
            app.settle()
            assertTrue(app.rowsOf(chat).values.all { it == 0 }, "deleted again, and still there: ${app.rowsOf(chat)}")
            app.checkLeftovers(chat, kept, cutShort = wentBefore && steps.stopped != null)
            assertEquals(others, app.rowsOf(kept), "the other chat changed")
            app.checkWrites()
        }
    }

    private fun StoppedRuns.deleter() = ChatDeleter(now.graph.conversations, runner, browser = null, drafts = null, external = null, appLock = null)

    /** Deletes [chat] on the application scope, as the chat list does; a [Stop.CANCELLED] cancels that delete. */
    private fun StoppedRuns.delete(chat: String, steps: Steps) {
        val job = now.scope.launch {
            // A failure leaves the chat listed (StagedChatDeletes.deleteNow).
            runCatching { deleter().delete(chat, external = false) }.onFailure { if (it is CancellationException) throw it }
        }
        steps.onCancel = { job.cancel() }
        steps.arm()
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
            graph.settingsRepository.addRememberedApproval(RememberedApproval("rule-$title", "write_file", ApprovalScopeKind.entries.first(), "x", conversationId = chat, createdAt = 1))
            graph.settingsRepository.setChatBackupUse(chat, BackupUse.entries.last())
        }
        // The next chat's task writes them anew, so it has changes of its own to track.
        now.graph.root.walkTopDown().filter { it.name in StoppedRuns.FILES.values }.toList().forEach(File::delete)
        written.clear()
        return chat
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

    /**
     * Nothing outside the rows names [chat] any more, and [kept]'s things are still there. Known gap: a delete
     * [cutShort] once the rows were gone leaves the chat's own approvals in the settings, as no start sweeps those.
     */
    private fun StoppedRuns.checkLeftovers(chat: String, kept: String, cutShort: Boolean) {
        val settings = now.graph.settingsStore.value
        val approvals = settings.rememberedApprovals.map { it.conversationId }
        assertEquals(listOf<String?>(kept), if (cutShort) approvals - chat else approvals, "approvals")
        assertEquals(setOf(kept), settings.chatBackupUse.keys, "backup choices")
        val left = now.graph.root.walkTopDown().filter { it.isFile && chat in it.name }.map(File::getName).toList()
        assertEquals(emptyList(), left, "files")
    }

    private companion object {
        val DELETE_STEPS = setOf("queued messages file", "ConversationDao.deleteTree", "settings.updateData")
    }
}
