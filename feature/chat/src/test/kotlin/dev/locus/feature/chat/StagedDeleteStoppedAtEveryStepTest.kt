package dev.locus.feature.chat

import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.FakeDatabase
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.Steps
import dev.locus.core.testing.Stop
import dev.locus.core.testing.TestDisk
import dev.locus.core.testing.TestProcess
import dev.locus.core.testing.everyStep
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A chat deleted from the chat list, with its undo window, stopped at every write: the file that keeps the staged
 * delete, the delete itself, and the files that go with the chat (docs/TESTING.md, "Stopped at every step"). Whatever
 * stops it, the chat ends whole or gone, the other chat is untouched, an Undo that was saved holds, and a delete that
 * was saved is finished by the next start.
 *
 * This module's tests have no desktop SQLite, so the database is the in-memory one, kept across the restart as the disk
 * would be; the delete's own rows are stopped on the real one in `:core:data` (`DeleteStoppedAtEveryStepTest`).
 */
class StagedDeleteStoppedAtEveryStepTest {
    @Test
    fun `the window passes and the chat goes`() {
        everyStep(expected = setOf(STAGED, "ConversationDao.deleteTree", "draft file")) { steps -> attempt(steps, undoAfterMs = null) }
    }

    @Test
    fun `Undo in the window brings the chat back for good`() {
        everyStep(expected = setOf(STAGED)) { steps -> attempt(steps, undoAfterMs = 2_000) }
    }

    /** With [Stop.CANCELLED] and [Stop.CANCELLED_AFTER] the user takes Undo at that very write. */
    private fun attempt(steps: Steps, undoAfterMs: Long?) = runTest {
        Phone(this, steps).use { phone ->
            val going = phone.chat("going")
            val other = phone.chat("other")
            phone.app.staged.listed.first()

            var undone = false
            lateinit var batch: StagedBatch
            fun undo() {
                undone = undone || phone.app.staged.undo(batch).contains(going)
            }
            steps.onCancel = ::undo
            steps.arm()
            phone.inApp { batch = phone.app.staged.stage(listOf(going), host = this) }
            if (undoAfterMs != null) {
                delay(undoAfterMs)
                if (steps.alive) undo()
                delay(1)
            }
            if (steps.alive) {
                delay(STAGED_DELETE_BACKSTOP_MS + DELETED_WITHIN_MS)
                if (steps.alive) phone.check(going, other, undone, steps)
            }

            // What was on the disk when the process died decides, not what it had in mind.
            val saves = steps.taken.count { it == STAGED } - if (steps.stopped == STAGED && !steps.alive) 1 else 0
            phone.restart()
            assertTrue(steps.alive || saves != 1 || phone.has(going), "deleted at once, with its window still open")
            val offered = phone.app.staged.unoffered(host = this)
            if (!steps.alive && saves == 1 && undoAfterMs != null) assertEquals(listOf(going), offered.flatten(), "Undo isn't offered again")
            delay(STAGED_DELETE_BACKSTOP_MS + DELETED_WITHIN_MS)
            phone.check(going, other, undone && steps.alive, steps)
            val finished = undoAfterMs == null && !undone && steps.stopped != "ConversationDao.deleteTree" && (steps.alive || saves > 0) && steps.how != Stop.FAILED
            if (finished) assertFalse(phone.has(going), "a delete that was saved wasn't finished")
            assertFalse(phone.stagedFile.exists(), "still staged on disk: ${phone.stagedFile.takeIf(File::exists)?.readText()}")
        }
    }

    /** One process with its staged deletes. */
    private class App(val process: TestProcess, val staged: StagedChatDeletes)

    /** The disk, and the process running on it. */
    private class Phone(private val test: TestScope, steps: Steps) : AutoCloseable {
        private val database = FakeDatabase()
        private val folders = mutableListOf(Files.createTempDirectory("locus-staged").toFile())
        var app = start(TestDisk(folders.first(), SETTINGS), steps)
            private set

        val stagedFile: File get() = File(app.process.graph.context.noBackupFilesDir, "staged-deletes.json")
        private val drafts: File get() = File(app.process.graph.context.noBackupFilesDir, ChatDrafts.DIR)

        private fun start(disk: TestDisk, steps: Steps): App {
            val process = TestProcess(disk, test.testScheduler, steps, inMemory = database)
            val graph = process.graph
            val noBackup = graph.context.noBackupFilesDir
            val drafts = ChatDrafts(File(noBackup, ChatDrafts.DIR)) { steps.background("draft file", it::run) }
            val file = File(noBackup, "staged-deletes.json")
            val store = StagedDeleteStore(file, StoreWrites(steps, file), now = { 1_000_000L + test.testScheduler.currentTime })
            val deleter = graph.chatDeleter(drafts)
            // As `LocusStartup` does.
            process.scope.launch { deleter.finishCutShort() }
            val staged = StagedChatDeletes(process.scope, graph.conversations, graph.runner, deleter, drafts, store = store)
            staged.presence = MutableStateFlow(emptySet())
            process.scope.launch { staged.listed.collect {} }
            return App(process, staged)
        }

        suspend fun restart() {
            val disk = app.process.end().also { folders += it.root }
            app = start(disk, Steps())
            delay(1_000)
        }

        suspend fun <T> inApp(block: suspend () -> T): T = withContext(app.process.scope.coroutineContext) { block() }

        suspend fun chat(title: String): String = inApp {
            val conversations = app.process.graph.conversations
            val id = conversations.create(ScriptedProvider.config.id).id
            conversations.appendUserMessage(id, title)
            File(drafts.apply { mkdirs() }, "$id.txt").writeText("unsent in $title")
            id
        }

        suspend fun has(chat: String) = app.process.stored.conversationDao.get(chat) != null

        /** [going] whole or gone, back if it was [undone], and [other] as it was. */
        suspend fun check(going: String, other: String, undone: Boolean, steps: Steps) {
            val stored = app.process.stored
            assertEquals(1, stored.messageDao.tree(other).size, "the other chat's message")
            assertTrue(has(other) && File(drafts, "$other.txt").isFile, "the other chat lost something")
            // A chat that went stays in it for good; one that is there must be shown.
            if (has(going)) assertFalse(going in app.staged.hidden.value, "still there and still hidden")
            val listed = app.process.graph.conversations.listed.first().map { it.id }
            assertEquals(if (has(going)) setOf(going, other) else setOf(other), listed.toSet())
            assertEquals(if (has(going)) 1 else 0, stored.messageDao.tree(going).size, "half deleted: its message")
            if (undone) assertTrue(has(going), "deleted although Undo was taken")
            val draft = File(drafts, "$going.txt").isFile
            if (has(going)) assertTrue(draft, "half deleted: its draft is gone")
            // A process that couldn't delete it leaves it to the next start.
            else if (app.process.steps !== steps || steps.stopped != "draft file") assertFalse(draft, "half deleted: its draft is still on disk")
        }

        override fun close() {
            folders += app.process.end().root
            folders.forEach { it.deleteRecursively() }
        }
    }

    /**
     * The store's own thread, each save counted as a step (the first block is the load at the start). A save that fails
     * finds a folder in place of its temporary file, so the store meets a real failed write.
     */
    private class StoreWrites(private val steps: Steps, private val file: File) : CoroutineDispatcher() {
        private var loaded = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (!loaded) {
                loaded = true
                return block.run()
            }
            try {
                steps.file(STAGED, block::run)
            } catch (_: IOException) {
                File(file.path + ".tmp").mkdirs()
                block.run()
            }
        }
    }

    private companion object {
        const val STAGED = "staged deletes file"

        /** Longer than a delete waits for the draft's and the queue's threads when one of them can't write. */
        const val DELETED_WITHIN_MS = 20_000L
        val SETTINGS = AppSettings(
            providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
            autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        )
    }
}
