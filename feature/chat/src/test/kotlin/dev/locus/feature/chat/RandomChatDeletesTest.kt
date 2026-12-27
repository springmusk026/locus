package dev.locus.feature.chat

import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.lock.DeviceSecurity
import dev.locus.core.data.repository.ChatDrafts
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Part
import dev.locus.core.testing.FakeDatabase
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.SeededRule
import dev.locus.core.testing.TestDisk
import dev.locus.core.testing.TestProcess
import dev.locus.core.testing.shorterLists
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random

/** What can happen to the chats of a chat list with Undo. */
private enum class Deed { NEW, WRITE, RENAME, PIN, LOCK, DRAFT, DELETE, UNDO, MESSAGE_GONE, OPEN, CLOSE, WAIT, RESTART }

private data class Step(val deed: Deed, val who: Int, val how: Int) {
    override fun toString() = "$deed($who, $how)"
}

/** All that is stored of a chat, so one that comes back is compared whole. */
private data class Stored(val title: String?, val pinned: Boolean, val locked: Boolean, val draft: String?, val messages: List<String>)

/** A delete in its undo window: its chats still hidden, each with the draft it had, and when it is committed. */
private class Window(var batch: StagedBatch, val drafts: MutableMap<String, String?>, var until: Long)

/**
 * Deletes from the chat list with their Undo, in random order with everything else that happens to a chat (#877). After every
 * action the stored chats are exactly those not deleted for good, each as the user left it, and the list hides those whose
 * delete can still be undone (docs/design/chat-selection.md, "The undo window"). The in-memory database is kept across a
 * restart, as this module's tests have no SQLite.
 */
class RandomChatDeletesTest {
    @Test
    fun `whatever happens in the undo window, a chat is whole or gone`() =
        SeededRule(cases = CASES, shorter = ::shorterLists, show = { it.joinToString(" ") }) { r -> r.steps() }.holds(::problem)

    private fun Random.steps() = List(3) { step(Deed.NEW) } + List(nextInt(5, LONGEST)) { step(if (nextInt(3) == 0) Deed.DELETE else Deed.entries.random(this)) }

    private fun Random.step(deed: Deed) = Step(deed, nextInt(NUMBERS), nextInt(NUMBERS))

    private fun problem(steps: List<Step>): String? {
        var problem: String? = null
        runTest {
            ListOnPhone(this).use { phone ->
                val user = ListUser(phone)
                for ((at, step) in steps.withIndex()) {
                    problem = (user.take(step) ?: user.broken())?.let { "after action ${at + 1}, $step: $it" }
                    if (problem != null) break
                }
            }
        }
        return problem
    }

    private companion object {
        const val CASES = 100
        const val LONGEST = 30
        const val NUMBERS = 60
    }
}

/** The disk, and the process of the app that runs on it. */
private class ListOnPhone(private val test: TestScope) : AutoCloseable {
    class App(val process: TestProcess, val staged: StagedChatDeletes, val drafts: ChatDrafts, val lock: AppLock, val shown: MutableStateFlow<Set<String>>)

    private val database = FakeDatabase()
    private val folders = mutableListOf(Files.createTempDirectory("locus-deletes").toFile())
    var app = start(TestDisk(folders.first(), SETTINGS))
        private set
    val now: Long get() = STARTED + test.testScheduler.currentTime

    private fun start(disk: TestDisk): App {
        val process = TestProcess(disk, test.testScheduler, inMemory = database)
        val graph = process.graph
        val noBackup = graph.context.noBackupFilesDir
        val drafts = ChatDrafts(File(noBackup, ChatDrafts.DIR))
        val lock = AppLock.forTest(graph.settingsRepository, DeviceSecurity { true }, process.scope)
        val deleter = graph.chatDeleter(drafts, appLock = lock)
        val store = StagedDeleteStore(File(noBackup, "staged-deletes.json"), EmptyCoroutineContext, now = { now })
        // As `LocusStartup` does.
        process.scope.launch { deleter.finishCutShort() }
        val staged = StagedChatDeletes(process.scope, graph.conversations, graph.runner, deleter, drafts, store = store)
        val shown = MutableStateFlow(emptySet<String>())
        staged.presence = shown
        process.scope.launch { staged.listed.collect {} }
        return App(process, staged, drafts, lock, shown)
    }

    /** The process dies, and the next chat list offers the Undo messages that were lost. */
    suspend fun restart(): List<StagedBatch> {
        val disk = app.process.end().also { folders += it.root }
        app = start(disk)
        delay(SETTLED_MS)
        return inApp { staged.unoffered(host = this@ListOnPhone) }
    }

    suspend fun <T> inApp(block: suspend App.() -> T): T = withContext(app.process.scope.coroutineContext) { app.block() }.also { delay(SETTLED_MS) }

    override fun close() {
        folders += app.process.end().root
        folders.forEach { it.deleteRecursively() }
    }

    companion object {
        const val SETTLED_MS = 100L
        private const val STARTED = 1_000_000L
        private val SETTINGS = AppSettings(
            providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
            autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        )
    }
}

/** Does the steps as the user would, and knows what must be left. */
private class ListUser(private val phone: ListOnPhone) {
    private val chats = LinkedHashMap<String, Stored>()
    private val windows = mutableListOf<Window>()
    private var open: String? = null
    private var said = 0

    private val hidden get() = windows.flatMapTo(HashSet()) { it.drafts.keys }

    suspend fun take(step: Step): String? {
        val problem = when (step.deed) {
            Deed.NEW -> create()
            Deed.DELETE -> delete(step)
            Deed.UNDO -> step.of(windows)?.let { undo(it) }
            Deed.MESSAGE_GONE -> step.of(windows)?.let { messageGone(it) }
            Deed.OPEN, Deed.CLOSE -> look(step.of(chats.keys).takeIf { step.deed == Deed.OPEN })
            Deed.WAIT -> pass(WAITS[step.how % WAITS.size])
            Deed.RESTART -> restart()
            else -> step.of(chats.keys)?.let { change(it, step) }
        }
        windows.filter { it.until <= phone.now }.forEach(::commit)
        return problem
    }

    private fun <T> Step.of(from: Collection<T>): T? = if (from.isEmpty()) null else from.elementAt(who % from.size)

    private suspend fun create(): String? {
        val id = phone.inApp { process.graph.conversations.create(ScriptedProvider.config.id).id }
        phone.inApp { process.graph.conversations.appendUserMessage(id, "First ${++said}") }
        chats[id] = stored(id) ?: return "a new chat isn't stored"
        return null
    }

    /** One to three chats of the list. One that is open beside it closes. */
    private suspend fun delete(step: Step): String? {
        val listed = chats.keys - hidden
        val going = List(step.how % 3 + 1) { Step(step.deed, step.who + it, 0).of(listed) }.filterNotNull().distinct()
        if (going.isEmpty()) return null
        if (open in going) look(null)
        val from = phone.now
        val batch = phone.inApp { staged.stage(going, host = phone) }
        windows += Window(batch, going.associateWithTo(LinkedHashMap()) { chats.getValue(it).draft }, from + STAGED_DELETE_BACKSTOP_MS)
        return "not all of them were taken".takeIf { batch.toSet() != going.toSet() }
    }

    private suspend fun undo(window: Window): String? {
        windows -= window
        val back = phone.inApp { staged.undo(window.batch) }
        return "Undo didn't bring all of them back".takeIf { !back.containsAll(window.drafts.keys) }
    }

    private suspend fun messageGone(window: Window): String? {
        phone.inApp { staged.commit(window.batch).await() }
        commit(window)
        return null
    }

    /** The end of a window: its chats go, but for one that got a new draft meanwhile, which is the user's again. */
    private fun commit(window: Window) {
        windows -= window
        chats.keys.removeAll { id -> id in window.drafts && chats[id]?.draft.let { it == null || it == window.drafts[id] } }
    }

    /** [chat] comes on screen, however the user got there; one whose delete can be undone is theirs again. */
    private suspend fun look(chat: String?): String? {
        open = chat
        phone.inApp { shown.value = setOfNotNull(chat) }
        windows.forEach { it.drafts.remove(chat) }
        windows.removeAll { it.drafts.isEmpty() }
        return null
    }

    private suspend fun pass(ms: Long): String? {
        delay(ms)
        return null
    }

    private suspend fun restart(): String? {
        open = null
        val offered = phone.restart()
        val from = phone.now - ListOnPhone.SETTLED_MS
        windows.forEach { window ->
            window.batch = offered.singleOrNull { it.toSet() == window.drafts.keys } ?: return "Undo isn't offered again"
            window.until = from + STAGED_DELETE_BACKSTOP_MS
        }
        return "Undo is offered for something else".takeIf { offered.size != windows.size }
    }

    private suspend fun change(id: String, step: Step): String? {
        val was = chats.getValue(id)
        val text = "Text ${++said}"
        phone.inApp {
            val conversations = process.graph.conversations
            when (step.deed) {
                Deed.WRITE -> conversations.appendUserMessage(id, text)
                Deed.RENAME -> conversations.rename(id, text)
                Deed.PIN -> conversations.setPinned(id, !was.pinned)
                Deed.LOCK -> lock.setChatLocked(id, !was.locked)
                else -> drafts.set(id, text.takeIf { step.how % 3 > 0 }.orEmpty())
            }
        }
        chats[id] = when (step.deed) {
            Deed.WRITE -> was.copy(messages = was.messages + listOf(Part.Text(text)).toString())
            Deed.RENAME -> was.copy(title = text)
            Deed.PIN -> was.copy(pinned = !was.pinned)
            Deed.LOCK -> was.copy(locked = !was.locked)
            else -> was.copy(draft = text.takeIf { step.how % 3 > 0 })
        }
        return null
    }

    private suspend fun stored(id: String): Stored? = phone.app.process.stored.conversationDao.get(id)?.let { row ->
        val locked = id in phone.app.process.graph.settingsRepository.current().appLock.lockedChats
        Stored(row.title, row.pinned, locked, phone.app.drafts.get(id)?.ifEmpty { null }, phone.app.process.graph.conversations.history(id).map { it.parts.toString() })
    }

    /** What is wrong with what is stored or listed now, or null. */
    suspend fun broken(): String? {
        val there = phone.app.process.stored.conversationDao.observeVisible().first().map { it.id }
        val changed = chats.entries.firstOrNull { (id, chat) -> stored(id) != chat }
        val listed = there.filter { it !in phone.app.staged.hidden.value }.toSet()
        return when {
            changed != null -> "a chat isn't as the user left it: ${stored(changed.key)}, expected ${changed.value}"
            there.toSet() != chats.keys -> "${there.size} chats are stored, expected ${chats.size}"
            listed != chats.keys - hidden -> "${listed.size} chats are listed, expected ${chats.size - hidden.size}"
            else -> phone.app.process.escaped.firstOrNull()?.let { "an error nobody caught: $it" }
        }
    }

    private companion object {
        val WAITS = listOf(1_000L, 9_000L, 30_000L, 61_000L)
    }
}
