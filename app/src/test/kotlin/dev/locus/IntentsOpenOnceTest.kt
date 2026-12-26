package dev.locus

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import androidx.compose.runtime.mutableStateListOf
import androidx.core.os.BundleCompat
import androidx.lifecycle.SavedStateHandle
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.shortcuts.ChatShortcuts
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A share, a selection's Ask in a new chat and the New chat and Voice shortcuts open their chat on the back stack the
 * screen shows when it's ready, exactly once: through a rotation while the files are still being copied, and when
 * Android stops Locus before or just after the chat opened (#715).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class IntentsOpenOnceTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Kept on disk across "processes": what the app's no-backup storage keeps. */
    private val results = intentResults(context)

    /** One process: its graph (a shared database across processes) and its ShareViewModel. */
    private class Process(val share: ShareViewModel, val host: ViewModelHost)

    private lateinit var graph: TestGraph
    private val drafts = dev.locus.core.data.repository.ChatDrafts(dir = null)

    private fun TestScope.process(): Process {
        if (!::graph.isInitialized) graph = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(graph.settingsRepository, device = { false }, scope = backgroundScope)
        val shortcuts = ChatShortcuts(context, graph.conversations, backgroundScope, lock)
        val host = ViewModelHost()
        return Process(host.add(ShareViewModel(context, graph.conversations, graph.settingsRepository, graph.workspaceRepository, shortcuts, results, chatDrafts = drafts)), host)
    }

    private val hosts = mutableListOf<ViewModelHost>()

    private fun withProcesses(block: suspend TestScope.(newProcess: () -> ShareViewModel) -> Unit) = runTest {
        try {
            block { process().also { hosts += it.host }.share }
        } finally {
            hosts.forEach { it.clear() }
        }
    }

    private fun stack(vararg keys: NavKey) = mutableStateListOf(*keys)

    /** What Android gives the activity after the process died: [state]'s saved intents, written to a parcel and read back. */
    private fun afterProcessDeath(state: SavedStateHandle): SavedStateHandle {
        val saved = Bundle().apply { putParcelableArrayList(PendingIntents.KEY, ArrayList(state.get<ArrayList<Intent>>(PendingIntents.KEY).orEmpty())) }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(saved)
            parcel.setDataPosition(0)
            val read = parcel.readBundle(Intent::class.java.classLoader)!!
            return SavedStateHandle(mapOf(PendingIntents.KEY to BundleCompat.getParcelableArrayList(read, PendingIntents.KEY, Intent::class.java)))
        } finally {
            parcel.recycle()
        }
    }

    private fun saved(state: SavedStateHandle) = state.get<ArrayList<Intent>>(PendingIntents.KEY).orEmpty()

    private val photos = (1..3).map { Uri.parse("content://com.example.photos/media/IMG_$it.jpg") }

    private fun sharePhotos() = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*").putExtra(Intent.EXTRA_TEXT, "from the trip")
        .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(photos))

    private val draft = "from the trip\n\nShared files (in the workspace): inbox/IMG_1.jpg, inbox/IMG_2.jpg, inbox/IMG_3.jpg"

    /** As MainActivity's effect: each waiting intent handled on [backStack], with its key. */
    private fun TestScope.collect(
        pending: PendingIntents,
        backStack: MutableList<NavKey>,
        share: ShareViewModel,
        onScreen: suspend (() -> Unit) -> Unit = { it() },
    ) = launch {
        pending.handleEach { AppIntents.handle(it, backStack, context, share, key = pending.keyOf(it), onScreen = onScreen, letOthersGo = ::letOthersGo) {} }
    }

    @Test
    fun `a share whose files are still being copied when the screen rotates opens on the new screen, once`() = withProcesses { newProcess ->
        val share = newProcess()
        val copied = mutableListOf<Uri>()
        val slow = CompletableDeferred<Unit>()
        share.importFile = { uri -> copied += uri; slow.await(); "inbox/${uri.lastPathSegment}" }
        val state = SavedStateHandle()
        val pending = PendingIntents(state, results = results)
        pending.offer(sharePhotos())

        val before = stack(ConversationsRoute)
        val first = collect(pending, before, share)
        runCurrent()
        // Still copying: the intent waits in the saved state.
        assertEquals(1, saved(state).size)
        // Rotated: the composition that handled it goes, the ShareViewModel stays.
        first.cancel()
        val after = stack(ConversationsRoute)
        val job = collect(pending, after, share)
        runCurrent()
        slow.complete(Unit)
        runCurrent()

        val chats = graph.conversations.all.first()
        assertEquals(1, chats.size)
        assertEquals(listOf(ConversationsRoute, ChatRoute(chats.single().id, draft)), after.toList())
        assertEquals(listOf<NavKey>(ConversationsRoute), before.toList())
        assertEquals(photos, copied, "each file copied once")
        assertTrue(saved(state).isEmpty())
        job.cancel()
    }

    @Test
    fun `a share whose files are copied while Locus is in the background opens when it's back, on the screen then`() = withProcesses { newProcess ->
        val share = newProcess()
        share.importFile = { uri -> "inbox/${uri.lastPathSegment}" }
        val state = SavedStateHandle()
        val pending = PendingIntents(state, results = results)
        pending.offer(sharePhotos())
        val started = MutableStateFlow(false)

        // Stopped: its back stack is already saved, so nothing is added to it.
        val before = stack(ConversationsRoute)
        val first = collect(pending, before, share) { open -> started.first { it }; open() }
        runCurrent()
        assertEquals(listOf<NavKey>(ConversationsRoute), before.toList())
        assertEquals(1, saved(state).size, "not dropped before its chat opened")
        first.cancel()

        // Recreated and started.
        val after = stack(ConversationsRoute)
        val job = collect(pending, after, share)
        runCurrent()
        val chats = graph.conversations.all.first()
        assertEquals(1, chats.size)
        assertEquals(listOf(ConversationsRoute, ChatRoute(chats.single().id, draft)), after.toList())
        assertTrue(saved(state).isEmpty())
        job.cancel()
    }

    @Test
    fun `a share Android stops halfway through its files is replayed, copying only the rest, into one chat`() = withProcesses { newProcess ->
        val first = newProcess()
        val copied = mutableListOf<Uri>()
        first.importFile = { uri ->
            if (uri != photos.first()) awaitCancellation()
            copied += uri
            "inbox/${uri.lastPathSegment}"
        }
        val state = SavedStateHandle()
        PendingIntents(state, results = results).let { pending ->
            pending.offer(sharePhotos())
            val job = collect(pending, stack(ConversationsRoute), first)
            runCurrent()
            job.cancel()
        }
        // The process dies: its work goes with it.
        hosts.first().clear()
        assertTrue(graph.conversations.all.first().isEmpty())

        val second = newProcess()
        second.importFile = { uri -> copied += uri; "inbox/${uri.lastPathSegment}" }
        val restored = afterProcessDeath(state)
        val pending = PendingIntents(restored, results = results)
        val backStack = stack(ConversationsRoute)
        val job = collect(pending, backStack, second)
        runCurrent()

        val chats = graph.conversations.all.first()
        assertEquals(1, chats.size)
        assertEquals(listOf(ConversationsRoute, ChatRoute(chats.single().id, draft)), backStack.toList())
        assertEquals(photos, copied, "the file copied before isn't copied again")
        assertTrue(saved(restored).isEmpty())
        job.cancel()
    }

    /**
     * [intent] opens its chat; then Android keeps the saved state from before it opened (written at onStop) and the
     * process dies. The replay opens the same chat with the same draft on the restored screen, and makes no other.
     */
    private suspend fun TestScope.replayedFromBeforeItOpened(newProcess: () -> ShareViewModel, intent: Intent, expect: (String) -> ChatRoute) {
        val first = newProcess()
        val copied = mutableListOf<Uri>()
        first.importFile = { uri -> copied += uri; "inbox/${uri.lastPathSegment}" }
        val files = WaitingShareFiles.streams(intent)
        val state = SavedStateHandle()
        val pending = PendingIntents(state, results = results)
        pending.offer(intent)
        val savedAtStop = afterProcessDeath(state)
        val key = saved(savedAtStop).single().getStringExtra(PendingIntents.EXTRA_KEY)!!
        val backStack = stack(ConversationsRoute)
        val job = collect(pending, backStack, first)
        runCurrent()
        job.cancel()
        val id = graph.conversations.all.first().single().id
        assertEquals(listOf(ConversationsRoute, expect(id)), backStack.toList())
        hosts.first().clear()

        val second = newProcess()
        second.importFile = { uri -> copied += uri; "inbox/${uri.lastPathSegment}" }
        val replay = PendingIntents(savedAtStop, results = results)
        val restoredStack = stack(ConversationsRoute)
        val again = collect(replay, restoredStack, second)
        runCurrent()
        assertEquals(listOf(id), graph.conversations.all.first().map { it.id })
        assertEquals(listOf(ConversationsRoute, expect(id)), restoredStack.toList())
        assertEquals(files, copied, "each file copied once")

        // The record outlives the intent until a saved state without it is written, then goes.
        assertEquals(id, results.read(key).opened?.chatId)
        replay.stateSaved()
        assertEquals(IntentResults.Record(), results.read(key))
        again.cancel()
    }

    @Test
    fun `a share replayed from a saved state written before its chat opened opens that chat again, not a second`() = withProcesses { newProcess ->
        replayedFromBeforeItOpened(newProcess, sharePhotos()) { ChatRoute(it, draft) }
    }

    @Test
    fun `a selection's Ask in a new chat replayed from before it opened opens that chat again, not a second`() = withProcesses { newProcess ->
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "  what does this mean  ")
        replayedFromBeforeItOpened(newProcess, intent) { ChatRoute(it, "what does this mean") }
    }

    @Test
    fun `the New chat shortcut replayed from before it opened opens that chat again, not a second`() = withProcesses { newProcess ->
        replayedFromBeforeItOpened(newProcess, Intent(LaunchActions.NEW_CHAT)) { ChatRoute(it) }
    }

    @Test
    fun `the voice tile replayed from before it opened opens that voice chat again, not a second`() = withProcesses { newProcess ->
        replayedFromBeforeItOpened(newProcess, Intent(LaunchActions.VOICE)) { ChatRoute(it, voice = true) }
    }

    @Test
    fun `a new chat made while Locus is in the background opens on the recreated screen, once`() = withProcesses { newProcess ->
        val share = newProcess()
        val state = SavedStateHandle()
        val pending = PendingIntents(state, results = results)
        pending.offer(Intent(LaunchActions.NEW_CHAT))
        pending.offer(Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "a quote"))
        val started = MutableStateFlow(false)
        val before = stack(ConversationsRoute)
        val first = collect(pending, before, share) { open -> started.first { it }; open() }
        runCurrent()
        assertEquals(listOf<NavKey>(ConversationsRoute), before.toList())
        assertEquals(2, saved(state).size, "not dropped before its chat opened")
        first.cancel()

        val after = stack(ConversationsRoute)
        val job = collect(pending, after, share)
        runCurrent()
        val chats = graph.conversations.all.first()
        assertEquals(2, chats.size)
        assertEquals(setOf(ChatRoute::class), after.drop(1).map { it::class }.toSet())
        assertEquals(listOf(null, "a quote"), after.drop(1).map { (it as ChatRoute).draft })
        assertEquals(chats.map { it.id }.toSet(), after.drop(1).map { (it as ChatRoute).conversationId }.toSet())
        assertTrue(saved(state).isEmpty())
        job.cancel()
    }

    @Test
    fun `a fresh start deletes records left over, and a key another app names is never used`() = withProcesses { newProcess ->
        val share = newProcess()
        val state = SavedStateHandle()
        val pending = PendingIntents(state, results = results)
        // Another app's intent naming a key: Locus gives it its own.
        val intent = Intent(LaunchActions.NEW_CHAT).putExtra(PendingIntents.EXTRA_KEY, "00000000-0000-0000-0000-000000000000")
        results.opened("00000000-0000-0000-0000-000000000000", "someone-elses", null)
        pending.offer(intent)
        val backStack = stack(ConversationsRoute)
        val job = collect(pending, backStack, share)
        runCurrent()
        val id = graph.conversations.all.first().single().id
        assertEquals(listOf(ConversationsRoute, ChatRoute(id)), backStack.toList())
        job.cancel()

        PendingIntents(SavedStateHandle(), results = results)
        assertEquals(IntentResults.Record(), results.read("00000000-0000-0000-0000-000000000000"))
    }

    @Test
    fun `a record cut short by the process dying keeps what came before it`() = runTest {
        val key = "12345678-1234-1234-1234-123456789abc"
        results.imported(key, photos[0], "inbox/IMG_1.jpg")
        results.opened(key, "chat", "a draft ".repeat(10_000))
        java.io.File(context.noBackupFilesDir, "intent-results/$key").appendBytes(byteArrayOf(1, 0, 0))
        assertEquals(IntentResults.Record(mapOf(photos[0].toString() to "inbox/IMG_1.jpg"), IntentResults.Opened("chat", "a draft ".repeat(10_000), replayed = true)), results.read(key))
        // Only keys Locus gives name a file.
        results.opened("../../databases/locus.db", "chat", null)
        assertEquals(IntentResults.Record(), results.read("../../databases/locus.db"))
    }

    @Test
    fun `a share whose files are still being copied holds up no later notification tap or new chat`() = withProcesses { newProcess ->
        val share = newProcess()
        val slow = CompletableDeferred<Unit>()
        // A provider whose read doesn't return yet.
        share.importFile = { uri -> slow.await(); "inbox/${uri.lastPathSegment}" }
        val state = SavedStateHandle()
        val pending = PendingIntents(state, results = results)
        val backStack = stack(ConversationsRoute)
        val job = collect(pending, backStack, share)
        pending.offer(sharePhotos())
        runCurrent()
        pending.offer(OpenChatLink.attach(context, Intent(Intent.ACTION_MAIN), "a"))
        pending.offer(Intent(LaunchActions.NEW_CHAT))
        runCurrent()

        val newChat = graph.conversations.all.first().single().id
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), ChatRoute(newChat)), backStack.toList())
        assertEquals(listOf(Intent.ACTION_SEND_MULTIPLE), saved(state).map { it.action }, "only the share still waits")

        slow.complete(Unit)
        runCurrent()
        val shared = graph.conversations.all.first().map { it.id }.single { it != newChat }
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), ChatRoute(newChat), ChatRoute(shared, draft)), backStack.toList())
        assertTrue(saved(state).isEmpty())
        job.cancel()
    }

    @Test
    fun `a share held up by its files and then rotated still opens once, after the intents behind it`() = withProcesses { newProcess ->
        val share = newProcess()
        val slow = CompletableDeferred<Unit>()
        val copied = mutableListOf<Uri>()
        share.importFile = { uri -> copied += uri; slow.await(); "inbox/${uri.lastPathSegment}" }
        val state = SavedStateHandle()
        val pending = PendingIntents(state, results = results)
        pending.offer(sharePhotos())
        pending.offer(Intent(LaunchActions.WORKSPACE))
        val first = collect(pending, stack(ConversationsRoute), share)
        runCurrent()
        first.cancel()

        val after = stack(ConversationsRoute)
        val job = collect(pending, after, share)
        runCurrent()
        slow.complete(Unit)
        runCurrent()
        val id = graph.conversations.all.first().single().id
        assertEquals(listOf(ConversationsRoute, ChatRoute(id, draft)), after.toList(), "the workspace opened on the screen before")
        assertEquals(photos, copied, "each file copied once")
        assertTrue(saved(state).isEmpty())
        job.cancel()
    }

    @Test
    fun `a Direct Share goes to the chat's one screen, open further back or not, and a replay hands nothing over again`() = withProcesses { newProcess ->
        val share = newProcess()
        val target = graph.conversations.create(null).id
        val intoChat = { Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "for this chat")
            .putExtra(androidx.core.content.pm.ShortcutManagerCompat.EXTRA_SHORTCUT_ID, dev.locus.core.data.shortcuts.ChatShortcutPlan.idOf(target)) }
        val state = SavedStateHandle()
        val pending = PendingIntents(state, results = results)
        // The chat is open further back, with half a message in its box.
        drafts.set(target, "Half a question")
        val backStack = stack(ConversationsRoute, ChatRoute(target), WorkspaceRoute())
        val job = collect(pending, backStack, share)
        pending.offer(intoChat())
        val savedAtStop = afterProcessDeath(state)
        runCurrent()
        job.cancel()
        // The screen that was above it is behind it now, with what the user wrote there.
        assertEquals(listOf(ConversationsRoute, WorkspaceRoute(), ChatRoute(target)), backStack.toList())
        assertEquals("Half a question\n\nfor this chat", drafts.get(target))
        // The open composer is handed the shared words, not the whole draft it already shows half of.
        assertEquals("for this chat", drafts.take(target)?.text)

        // Sent; then the saved state from before it opened is replayed onto the restored screen: nothing more.
        drafts.set(target, "")
        val restored = stack(*backStack.toTypedArray())
        val again = collect(PendingIntents(savedAtStop, results = results), restored, share)
        runCurrent()
        assertEquals(backStack.toList(), restored.toList())
        assertEquals(null, drafts.get(target))
        assertEquals(null, drafts.take(target))
        again.cancel()
    }

    @Test
    fun `a notification tap handled while Locus is stopped opens its chat on the screen shown once it's back`() = withProcesses { newProcess ->
        val share = newProcess()
        val state = SavedStateHandle()
        val pending = PendingIntents(state, results = results)
        pending.offer(OpenChatLink.attach(context, Intent(Intent.ACTION_MAIN), "a"))
        val started = MutableStateFlow(false)
        val before = stack(ConversationsRoute)
        val first = collect(pending, before, share) { open -> started.first { it }; open() }
        runCurrent()
        assertEquals(listOf<NavKey>(ConversationsRoute), before.toList())
        assertEquals(1, saved(state).size, "not dropped before its chat opened")
        first.cancel()

        val after = stack(ConversationsRoute)
        val job = collect(pending, after, share)
        runCurrent()
        assertEquals(listOf(ConversationsRoute, ChatRoute("a")), after.toList())
        assertTrue(saved(state).isEmpty())
        job.cancel()
    }
}
