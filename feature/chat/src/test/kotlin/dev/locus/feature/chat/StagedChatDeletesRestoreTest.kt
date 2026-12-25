package dev.locus.feature.chat

import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDeleter
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.Steps
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A staged delete outlives the process (#748): Android kills Locus in the undo window (the user swipes it away), and
 * the next process finds the batch in [StagedDeleteStore]. Each test stages with one [StagedChatDeletes] on its own
 * scope, cancels that scope without committing (the process dies), and builds the next one on a new scope over the
 * same database and file. The wall clock is [wall], the chats on screen [onScreen]; the backstops run on virtual time.
 */
class StagedChatDeletesRestoreTest {
    @get:Rule
    val main = MainDispatcherRule()

    @get:Rule
    val temp = TemporaryFolder()

    private val host = ViewModelHost()

    private var wall = 1_000_000L

    private val onScreen = MutableStateFlow<Set<String>>(emptySet())

    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun runTest(body: suspend TestScope.() -> Unit) = kotlinx.coroutines.test.runTest {
        try {
            body()
        } finally {
            host.clear()
        }
    }

    /** What outlives a process: the database (and its drafts) and the store's file. */
    private class Disk(val graph: TestGraph, val drafts: ChatDrafts, val file: File, val deleter: ChatDeleter)

    /** One process: its scope, which dies with it, and its [StagedChatDeletes]. */
    private class Process(val scope: CoroutineScope, val staged: StagedChatDeletes, val outcomes: MutableList<DeleteOutcome>)

    private fun TestScope.disk(): Disk {
        // With Steps, which stop nothing here, the queue's files go on the test's own time: a delete ends with them.
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler), steps = Steps())
        val drafts = ChatDrafts(dir = null)
        val lock = AppLock.forTest(g.settingsRepository, DeviceSecurity { true }, backgroundScope)
        val deleter = ChatDeleter(g.conversations, g.runner, g.browser, drafts, g.externalAgents, lock, io = g.io)
        return Disk(g, drafts, File(temp.root, "no-backup/staged-deletes.json"), deleter)
    }

    private fun Disk.store() = StagedDeleteStore(file, io = EmptyCoroutineContext, now = { wall })

    private fun TestScope.start(d: Disk): Process {
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val staged = StagedChatDeletes(scope, d.graph.conversations, d.graph.runner, d.deleter, d.drafts, d.graph.externalAgents, store = d.store())
        staged.presence = onScreen
        val outcomes = mutableListOf<DeleteOutcome>()
        scope.launch { staged.outcomes.collect { outcomes += it } }
        runCurrent()
        return Process(scope, staged, outcomes)
    }

    private suspend fun TestGraph.chat(title: String, text: String): String {
        val id = conversations.create(ScriptedProvider.config.id).id
        conversations.appendUserMessage(id, text)
        conversations.rename(id, title)
        return id
    }

    /** A chat list's model on [p], showing its list. */
    private fun TestScope.chatList(d: Disk, p: Process): ConversationsViewModel {
        val g = d.graph
        val vm = host.add(
            ConversationsViewModel(
                g.conversations, g.settingsRepository, g.directory, g.runner, g.library, g.tasks, g.workspaceRepository,
                browser = g.browser, external = g.externalAgents, appScope = p.scope, stagedDeletes = p.staged,
            ),
        )
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        return vm
    }

    private suspend fun ConversationsViewModel.rows(until: (List<String>) -> Boolean = { true }): List<String> =
        uiState.first { it is ConversationsUiState.Ready && until(it.rows.map { r -> r.conversation.id }) }
            .let { (it as ConversationsUiState.Ready).rows.map { r -> r.conversation.id } }

    /** Stages [ids] from a chat list of a new process, which then dies [after] ms of wall clock later. */
    private suspend fun TestScope.stageThenDie(d: Disk, vararg ids: String, after: Long) {
        val a = start(d)
        val vm = chatList(d, a)
        vm.rows { it.containsAll(ids.toList()) }
        runCurrent()
        assertEquals(ids.toList(), vm.stageDelete(ids.toList(), host = Any()))
        runCurrent()
        assertEquals(ids.toSet(), d.store().load().flatMap { it.ids }.toSet(), "saved as it was staged")
        host.clear()
        a.scope.cancel()
        runCurrent()
        wall += after
    }

    @Test
    fun `a batch whose window passed while the process was dead is deleted a moment after the next start`() = runTest {
        val d = disk()
        val x = d.graph.chat("X", "one")
        val y = d.graph.chat("Y", "two")
        stageThenDie(d, x, after = STAGED_DELETE_BACKSTOP_MS + 5_000)
        assertNotNull(d.graph.conversations.get(x), "nothing was deleted before the process died")

        // No chat list: Locus started from a notification, a shortcut or a worker.
        val b = start(d)
        assertEquals(setOf(x), b.staged.hidden.value, "hidden again at once")
        assertEquals(emptyList(), b.staged.unoffered(host = Any()), "no Undo: its minute is over")
        advanceTimeBy(RESTORE_GRACE_MS - 1_000)
        runCurrent()
        assertNotNull(d.graph.conversations.get(x), "not at once: this launch may be opening it")

        advanceTimeBy(2_000)
        runCurrent()
        d.graph.conversations.listed.first { list -> list.none { it.id == x } }
        runCurrent()
        assertNull(d.graph.conversations.get(x))
        assertNotNull(d.graph.conversations.get(y))
        assertEquals(emptyList(), d.store().load(), "the file is emptied")
        assertTrue(b.outcomes.isEmpty())
    }

    @Test
    fun `a chat opened in the grace after a passed window is kept, and one on screen at the start isn't staged`() = runTest {
        val d = disk()
        val opened = d.graph.chat("Opened", "one")
        val shown = d.graph.chat("Shown", "two")
        val idle = d.graph.chat("Idle", "three")
        stageThenDie(d, opened, shown, idle, after = STAGED_DELETE_BACKSTOP_MS * 2)
        // A chat screen Android restored is up before the restore runs.
        onScreen.value = setOf(shown)

        val b = start(d)
        assertEquals(setOf(opened, idle), b.staged.hidden.value)
        // Its shortcut opened the other a moment later.
        advanceTimeBy(3_000)
        onScreen.value = setOf(shown, opened)
        runCurrent()
        assertEquals(setOf(idle), b.staged.hidden.value, "opened: the user's again")
        advanceTimeBy(RESTORE_GRACE_MS)
        runCurrent()
        d.graph.conversations.listed.first { list -> list.none { it.id == idle } }
        runCurrent()

        assertNotNull(d.graph.conversations.get(opened))
        assertNotNull(d.graph.conversations.get(shown))
        assertNull(d.graph.conversations.get(idle))
        assertEquals(emptyList(), d.store().load())
    }

    @Test
    fun `a batch whose commit had begun is staged again for the grace, not deleted at once`() = runTest {
        val d = disk()
        val x = d.graph.chat("X", "one")
        d.store().save(listOf(SavedBatch(listOf(x), stagedAt = 0)))

        val b = start(d)
        assertEquals(setOf(x), b.staged.hidden.value)
        assertEquals(emptyList(), b.staged.unoffered(host = Any()))
        advanceTimeBy(RESTORE_GRACE_MS - 1_000)
        runCurrent()
        assertNotNull(d.graph.conversations.get(x))
        advanceTimeBy(2_000)
        runCurrent()
        d.graph.conversations.listed.first { list -> list.none { it.id == x } }
        assertNull(d.graph.conversations.get(x))
    }

    @Test
    fun `a batch still in its window is hidden again, its Undo offered, and Undo brings it back`() = runTest {
        val d = disk()
        val x = d.graph.chat("X", "one")
        val y = d.graph.chat("Y", "two")
        stageThenDie(d, x, after = 20_000)

        val b = start(d)
        assertTrue(x in b.staged.hidden.value, "staged again")
        val vm = chatList(d, b)
        assertEquals(listOf(y), vm.rows { y in it })
        val offered = vm.unofferedDeletes(host = Any())
        assertEquals(listOf(listOf(x)), offered)

        assertEquals(setOf(x), vm.undoDelete(offered.single()))
        assertEquals(setOf(x, y), vm.rows { it.size == 2 }.toSet())
        runCurrent()
        assertEquals(emptyList(), d.store().load(), "an undone batch is no longer saved")
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS * 2)
        runCurrent()
        assertNotNull(d.graph.conversations.get(x))
    }

    @Test
    fun `a batch still in its window and not undone is deleted once only its remaining time has passed`() = runTest {
        val d = disk()
        val x = d.graph.chat("X", "one")
        stageThenDie(d, x, after = 40_000)

        start(d)
        advanceTimeBy(19_000)
        runCurrent()
        assertNotNull(d.graph.conversations.get(x), "20 s of the window were left")
        advanceTimeBy(2_000)
        runCurrent()
        d.graph.conversations.listed.first { list -> list.none { it.id == x } }
        assertNull(d.graph.conversations.get(x))
        runCurrent()
        assertEquals(emptyList(), d.store().load())
    }

    @Test
    fun `a clock set back can't make the restored window longer than a whole one`() = runTest {
        val d = disk()
        val x = d.graph.chat("X", "one")
        stageThenDie(d, x, after = -3_600_000)

        start(d)
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS + 1_000)
        runCurrent()
        d.graph.conversations.listed.first { list -> list.none { it.id == x } }
        assertNull(d.graph.conversations.get(x))
    }

    @Test
    fun `undone and committed batches are not restored`() = runTest {
        val d = disk()
        val x = d.graph.chat("X", "one")
        val y = d.graph.chat("Y", "two")
        val z = d.graph.chat("Z", "three")
        val a = start(d)
        val vm = chatList(d, a)
        vm.rows { it.size == 3 }
        runCurrent()
        val undone = vm.stageDelete(listOf(x), host = Any())
        val committed = vm.stageDelete(listOf(y), host = Any())
        runCurrent()
        assertEquals(setOf(x), vm.undoDelete(undone))
        // Its end, not only the list without it: what is kept beside the rows goes after them.
        vm.commitDelete(committed).await()
        assertNull(d.graph.conversations.get(y))
        runCurrent()
        assertEquals(emptyList(), d.store().load(), "nothing left to save")
        host.clear()
        a.scope.cancel()
        runCurrent()
        wall += STAGED_DELETE_BACKSTOP_MS * 2

        val b = start(d)
        runCurrent()
        assertEquals(emptySet(), b.staged.hidden.value)
        assertEquals(emptyList(), b.staged.unoffered(host = Any()))
        assertNotNull(d.graph.conversations.get(x))
        assertNotNull(d.graph.conversations.get(z))
    }

    @Test
    fun `a file that can't be read stages nothing`() = runTest {
        val d = disk()
        val x = d.graph.chat("X", "one")
        d.file.parentFile?.mkdirs()
        d.file.writeText("{\"batches\":[{\"ids\":\"not a list\"")
        wall += STAGED_DELETE_BACKSTOP_MS * 2

        val b = start(d)
        val vm = chatList(d, b)
        assertEquals(listOf(x), vm.rows { x in it })
        assertEquals(emptySet(), b.staged.hidden.value)
        assertEquals(emptyList(), b.staged.unoffered(host = Any()))
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS * 2)
        runCurrent()
        assertNotNull(d.graph.conversations.get(x))

        d.file.writeText("[1, 2]")
        assertEquals(emptyList(), d.store().load())
        d.file.delete()
        assertEquals(emptyList(), d.store().load(), "no file: nothing staged")
    }

    @Test
    fun `at the restore's commit a chat working or with a draft typed since is kept, as without a process death`() = runTest {
        val d = disk()
        val g = d.graph
        g.workspace.resolve("notes.md").writeText("buy milk")
        val busy = g.chat("Busy", "one")
        val drafted = g.chat("Drafted", "two")
        val idle = g.chat("Idle", "three")
        d.drafts.set(drafted, "old draft")
        stageThenDie(d, busy, drafted, idle, after = STAGED_DELETE_BACKSTOP_MS + 1_000)
        // While Locus was closed: the chat's draft changed, and the next process starts a run in the other.
        d.drafts.set(drafted, "typed since")
        val hold = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        g.heldReply(hold, asked)
        g.runner.send(busy, "read my notes")
        asked.await()
        assertTrue(g.runner.states.value[busy]?.running == true)

        val b = start(d)
        advanceTimeBy(RESTORE_GRACE_MS + 1_000)
        runCurrent()
        g.conversations.listed.first { list -> list.none { it.id == idle } }
        runCurrent()

        assertNull(g.conversations.get(idle))
        assertNotNull(g.conversations.get(busy), "stopping its run can't be undone")
        assertNotNull(g.conversations.get(drafted), "its draft is the user's")
        assertEquals(listOf(DeleteOutcome(failed = 0, keptWorking = 1, keptInUse = 1)), b.outcomes)
        assertEquals(emptySet(), b.staged.hidden.value - idle, "the kept chats are listed again")
        assertEquals(emptyList(), d.store().load())
        hold.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `a write that fails removes the file, so a chat deleted and imported again survives the next start`() = runTest {
        val d = disk()
        val x = d.graph.chat("X", "one")
        val y = d.graph.chat("Y", "two")
        val row = assertNotNull(d.graph.database.conversationDao.get(x))
        val a = start(d)
        val vm = chatList(d, a)
        vm.rows { it.size == 2 }
        runCurrent()
        val first = vm.stageDelete(listOf(x), host = Any())
        vm.stageDelete(listOf(y), host = Any())
        runCurrent()
        assertEquals(setOf(x, y), d.store().load().flatMap { it.ids }.toSet())
        // The disk refuses the next write: the temporary file can't be made.
        File(d.file.path + ".tmp").mkdirs()
        File(d.file.path + ".tmp", "busy").writeText("")
        vm.commitDelete(first)
        d.graph.conversations.listed.first { list -> list.none { it.id == x } }
        runCurrent()
        assertTrue(!d.file.exists(), "not the old file, which still names the deleted chat")

        // Imported again under the same id, then Locus is swiped away.
        d.graph.database.conversationDao.upsert(row)
        d.graph.conversations.appendUserMessage(x, "one")
        runCurrent()
        host.clear()
        a.scope.cancel()
        runCurrent()
        wall += STAGED_DELETE_BACKSTOP_MS * 2

        val b = start(d)
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS * 2)
        runCurrent()
        assertEquals(emptySet(), b.staged.hidden.value)
        assertNotNull(d.graph.conversations.get(x), "the chat imported again is kept")
    }

    @Test
    fun `a chat deleted, then imported again under the same id, survives the next start`() = runTest {
        val d = disk()
        val x = d.graph.chat("X", "one")
        val row = assertNotNull(d.graph.database.conversationDao.get(x))
        val a = start(d)
        val vm = chatList(d, a)
        vm.rows { x in it }
        runCurrent()
        vm.commitDelete(vm.stageDelete(listOf(x), host = Any()))
        d.graph.conversations.listed.first { list -> list.none { it.id == x } }
        runCurrent()
        d.graph.database.conversationDao.upsert(row)
        d.graph.conversations.appendUserMessage(x, "one")
        runCurrent()
        host.clear()
        a.scope.cancel()
        runCurrent()
        wall += STAGED_DELETE_BACKSTOP_MS * 2

        val b = start(d)
        advanceTimeBy(STAGED_DELETE_BACKSTOP_MS * 2)
        runCurrent()
        assertEquals(emptySet(), b.staged.hidden.value)
        assertNotNull(d.graph.conversations.get(x))
    }

    @Test
    fun `the store reads back what it wrote, and a failed write leaves no file`() = runTest {
        val d = disk()
        val store = d.store()
        val batch = SavedBatch(listOf("a", "b"), stagedAt = 42, drafts = mapOf("a" to "hi"))
        store.save(listOf(batch))
        assertEquals(listOf(batch), store.load())

        File(d.file.path + ".tmp").mkdirs()
        File(d.file.path + ".tmp", "busy").writeText("")
        store.save(listOf(batch.copy(ids = listOf("b"))))
        assertTrue(!d.file.exists())
        assertEquals(emptyList(), store.load())
    }

    /** A model reply that waits for [hold], so the run stays running until the test lets it go. */
    private fun TestGraph.heldReply(hold: CompletableDeferred<Unit>, asked: CompletableDeferred<Unit>) {
        var first = true
        http = { request ->
            if (request.url.host == "llm.test" && first) {
                first = false
                asked.complete(Unit)
                hold.await()
                respond(ScriptedProvider.toolCall("call_1", "read_file", """{"path":"notes.md"}"""), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond(ScriptedProvider.text("Read it."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
    }
}
