package dev.locus

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Launch actions, shares and notification taps waiting for setup survive MainActivity being recreated and the
 * process dying, and each is handled once (#678).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PendingIntentsTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun TestScope.share(): ShareViewModel {
        val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(g.settingsRepository, device = { false }, scope = backgroundScope)
        val shortcuts = ChatShortcuts(context, g.conversations, backgroundScope, lock)
        return host.add(ShareViewModel(context, g.conversations, g.settingsRepository, g.workspaceRepository, shortcuts, intentResults(context)))
    }

    private fun withShare(block: suspend TestScope.(ShareViewModel) -> Unit) = runTest {
        try {
            block(share())
        } finally {
            host.clear()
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

    private fun finishSetup(backStack: MutableList<NavKey>) {
        ScreenMoves.finishSetup(backStack, chatId = null)
        Snapshot.sendApplyNotifications()
    }

    @Test
    fun `a launch action waiting for setup is handled after the process died, once setup ends`() = withShare { share ->
        val state = SavedStateHandle()
        PendingIntents(state).apply {
            offer(OpenChatLink.attach(context, Intent(LaunchActions.WORKSPACE), "a"))
            // The activity goes while setup runs: its collector is cancelled before setup ends.
            val before = stack(OnboardingRoute)
            val job = launch { handleEach { AppIntents.handle(it, before, context, share) {} } }
            runCurrent()
            job.cancel()
            assertEquals(listOf<NavKey>(OnboardingRoute), before.toList())
        }

        // Back after Android killed Locus: setup's screen is restored, and the action still waits.
        val backStack = stack(OnboardingRoute)
        val job = launch { PendingIntents(afterProcessDeath(state)).handleEach { AppIntents.handle(it, backStack, context, share) {} } }
        runCurrent()
        assertEquals(listOf<NavKey>(OnboardingRoute), backStack.toList())
        finishSetup(backStack)
        runCurrent()
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), WorkspaceRoute()), backStack.toList())
        job.cancel()
    }

    @Test
    fun `the voice tile's action waiting for setup opens a voice chat after the activity is recreated`() = withShare { share ->
        val state = SavedStateHandle()
        PendingIntents(state).offer(Intent(LaunchActions.VOICE))
        val first = launch { PendingIntents(state).handleEach { AppIntents.handle(it, stack(OnboardingRoute), context, share) {} } }
        runCurrent()
        // Rotated during setup.
        first.cancel()

        val backStack = stack(OnboardingRoute)
        val job = launch { PendingIntents(state).handleEach { AppIntents.handle(it, backStack, context, share) {} } }
        runCurrent()
        finishSetup(backStack)
        runCurrent()
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (backStack.lastOrNull() !is ChatRoute) delay(10) } }
        assertTrue((backStack.last() as ChatRoute).voice)
        job.cancel()
    }

    @Test
    fun `an intent that was handled isn't handled again after recreation`() = withShare { share ->
        val state = SavedStateHandle()
        val handled = mutableListOf<String?>()
        val backStack = stack(ConversationsRoute)
        val first = launch { PendingIntents(state).handleEach { handled += it.action; AppIntents.handle(it, backStack, context, share) {} } }
        PendingIntents(state).offer(OpenChatLink.attach(context, Intent(LaunchActions.WORKSPACE), "a"))
        runCurrent()
        assertEquals(listOf<String?>(LaunchActions.WORKSPACE), handled)
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), WorkspaceRoute()), backStack.toList())
        first.cancel()

        // Recreated, and again after the process died: nothing waits, so nothing more opens.
        val again = launch { PendingIntents(state).handleEach { handled += it.action } }
        val restored = launch { PendingIntents(afterProcessDeath(state)).handleEach { handled += it.action } }
        runCurrent()
        assertEquals(listOf<String?>(LaunchActions.WORKSPACE), handled)
        again.cancel()
        restored.cancel()
    }

    /** A share as large as another app may send: long text and HTML, a big binary extra, many files and a long clip. */
    private fun hugeShare(n: Int): Intent {
        val uris = (1..1_000).map { android.net.Uri.parse("content://com.example.files/doc/$n/$it") }
        val clip = android.content.ClipData("shared ".repeat(10_000), arrayOf("text/plain", "image/png"), android.content.ClipData.Item("clip text ".repeat(50_000)))
        uris.forEach { clip.addItem(android.content.ClipData.Item(it)) }
        return Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putExtra(Intent.EXTRA_TEXT, "shared text $n ".repeat(100_000))
            .putExtra(Intent.EXTRA_SUBJECT, "subject ".repeat(10_000))
            .putExtra(Intent.EXTRA_HTML_TEXT, "<p>html</p>".repeat(100_000))
            .putExtra("com.example.THUMBNAIL", ByteArray(2_000_000))
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            .apply { clipData = clip }
    }

    /** The bytes [state]'s saved intents take in the activity's saved state, as Android parcels them. */
    private fun savedBytes(state: SavedStateHandle): Int {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(Bundle().apply { putParcelableArrayList(PendingIntents.KEY, ArrayList(state.get<ArrayList<Intent>>(PendingIntents.KEY).orEmpty())) })
            return parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun `huge shares waiting for setup keep the saved state small`() {
        val state = SavedStateHandle()
        val pending = PendingIntents(state)
        repeat(PendingIntents.MAX_WAITING + 2) { pending.offer(hugeShare(it)) }
        val bytes = savedBytes(state)
        // Binder's transaction buffer is 1 MB for the whole process; the activity's saved state must stay well under it.
        assertTrue(bytes < 300_000, "saved intents take $bytes bytes")
    }

    @Test
    fun `a huge share waiting for setup opens its draft after the process died, cut as a selection is`() = withShare { share ->
        val state = SavedStateHandle()
        val text = "look at this ".repeat(10_000)
        PendingIntents(state).offer(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_HTML_TEXT, "<b>x</b>".repeat(100_000)))

        val backStack = stack(OnboardingRoute)
        val job = launch { PendingIntents(afterProcessDeath(state)).handleEach { AppIntents.handle(it, backStack, context, share) {} } }
        runCurrent()
        finishSetup(backStack)
        runCurrent()
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (backStack.lastOrNull() !is ChatRoute) delay(10) } }
        assertEquals(text.take(PendingIntents.MAX_TEXT_CHARS).trim(), (backStack.last() as ChatRoute).draft)
        job.cancel()
    }

    @Test
    fun `a launch action carrying stray files and a bogus stream extra is saved as before, with no file list`() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("waiting-shares").toFile()
        try {
            val uris = (1..60).map { android.net.Uri.parse("content://com.example.files/doc/$it") }
            val launch = Intent(LaunchActions.WORKSPACE).putExtra(Intent.EXTRA_STREAM, "not a uri")
                .apply { clipData = android.content.ClipData.newRawUri("", uris.first()).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } } }
            val state = SavedStateHandle()
            PendingIntents(state, WaitingShareFiles(dir)).offer(launch)
            val saved = afterProcessDeath(state).get<ArrayList<Intent>>(PendingIntents.KEY)!!.single()
            assertEquals(LaunchActions.WORKSPACE, saved.action)
            assertEquals(null, saved.getStringExtra(WaitingShareFiles.EXTRA_LIST))
            assertTrue(dir.listFiles().orEmpty().isEmpty(), "only a share's files are listed")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `every file of a long share waiting for setup survives the process dying, and its list goes once handled`() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("waiting-shares").toFile()
        try {
            val uris = (1..60).map { android.net.Uri.parse("content://com.example.files.provider/root/storage/emulated/0/DCIM/Camera/IMG_20261220_1430${"%02d".format(it)}_HDR.jpg") }
            val share = Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                .apply { clipData = android.content.ClipData.newRawUri("", uris.first()).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) } } }
            val state = SavedStateHandle()
            PendingIntents(state, WaitingShareFiles(dir)).offer(share)
            assertTrue(savedBytes(state) < 300_000, "saved intents take ${savedBytes(state)} bytes")

            val handled = mutableListOf<Intent>()
            val job = launch { PendingIntents(afterProcessDeath(state), WaitingShareFiles(dir)).handleEach { handled += it } }
            runCurrent()
            val restored = handled.single()
            assertEquals(uris, WaitingShareFiles.streams(restored))
            assertEquals(uris, WaitingShareFiles.clipUris(restored))
            assertTrue(dir.listFiles().orEmpty().isEmpty(), "a handled share's list is deleted")
            job.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a widget row's chat link survives the process dying and still passes the token check`() = withShare { share ->
        val state = SavedStateHandle()
        PendingIntents(state).offer(dev.locus.widget.NeedsYouIntents.item(context, "a"))
        val restored = afterProcessDeath(state).get<ArrayList<Intent>>(PendingIntents.KEY)!!.single()
        assertEquals("a", OpenChatLink.chatId(context, restored))

        val backStack = stack(OnboardingRoute)
        val job = launch { PendingIntents(afterProcessDeath(state)).handleEach { AppIntents.handle(it, backStack, context, share) {} } }
        runCurrent()
        finishSetup(backStack)
        runCurrent()
        assertEquals(listOf(ConversationsRoute, ChatRoute("a")), backStack.toList())
        job.cancel()
    }

    /** The intents [pending] has waiting, as its collector is handed them. */
    private fun TestScope.waitingIn(pending: PendingIntents): List<Intent> = keyedIn(pending).map { it.first }

    /** [waitingIn] with each intent's key while it is handled (it goes once handled). */
    private fun TestScope.keyedIn(pending: PendingIntents): List<Pair<Intent, String?>> {
        val handled = mutableListOf<Pair<Intent, String?>>()
        val job = launch { pending.handleEach { handled += it to pending.keyOf(it) } }
        runCurrent()
        job.cancel()
        return handled
    }

    @Test
    fun `a saved state whose waiting intents aren't a list of intents restores nothing, without a crash`() = runTest {
        for (value in listOf<Any>("x", 42, arrayListOf("x", 1), Bundle())) {
            assertEquals(emptyList(), waitingIn(PendingIntents(SavedStateHandle(mapOf(PendingIntents.KEY to value)))), value.toString())
        }
        // Anything but intents in the list is skipped; the intents in it are kept.
        val mixed = SavedStateHandle(mapOf(PendingIntents.KEY to arrayListOf("x", Intent(LaunchActions.WORKSPACE))))
        assertEquals(listOf<String?>(LaunchActions.WORKSPACE), waitingIn(PendingIntents(mixed)).map { it.action })
    }

    @Test
    fun `no more than MAX_WAITING intents are restored, the newest`() = runTest {
        val many = ArrayList((1..10).map { Intent("dev.locus.action.TEST_$it") })
        val restored = waitingIn(PendingIntents(SavedStateHandle(mapOf(PendingIntents.KEY to many))))
        assertEquals((7..10).map { "dev.locus.action.TEST_$it" }, restored.map { it.action })
    }

    @Test
    fun `a restored intent is cut down as a saved copy is, and keeps only a key of the form Locus writes`() = runTest {
        val key = java.util.UUID.randomUUID().toString()
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "t".repeat(1_000_000))
            .putExtra("com.example.STRAY", "s".repeat(1_000)).putExtra(PendingIntents.EXTRA_KEY, key)
        val odd = Intent(LaunchActions.WORKSPACE).putExtra(PendingIntents.EXTRA_KEY, "../chat-of-another-app")
            .putExtra(WaitingShareFiles.EXTRA_LIST, "../../files/secret")
        val pending = PendingIntents(SavedStateHandle(mapOf(PendingIntents.KEY to arrayListOf(share, odd))))
        val (sent, action) = keyedIn(pending)
        assertEquals(PendingIntents.MAX_TEXT_CHARS, sent.first.getStringExtra(Intent.EXTRA_TEXT)!!.length)
        assertEquals(null, sent.first.getStringExtra("com.example.STRAY"))
        assertEquals(key, sent.second)
        assertEquals(null, action.second)
        assertEquals(null, action.first.getStringExtra(WaitingShareFiles.EXTRA_LIST))
    }

    @Test
    fun `after the process died each waiting intent keeps its key, and so the record of what it did`() = runTest {
        val results = intentResults(context)
        val state = SavedStateHandle()
        val before = PendingIntents(state, results = results)
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "hello")
        before.offer(share)
        val key = before.keyOf(share)!!
        results.opened(key, "chat-1", "hello")

        val after = PendingIntents(afterProcessDeath(state), results = intentResults(context))
        val (restored, restoredKey) = keyedIn(after).single()
        assertEquals(key, restoredKey)
        assertEquals("hello", restored.getStringExtra(Intent.EXTRA_TEXT))
        runCurrent()
        assertEquals("chat-1", intentResults(context).read(key).opened?.chatId)
    }

    @Test
    fun `another app's chat link with an outsized token isn't kept`() {
        val state = SavedStateHandle()
        PendingIntents(state).offer(Intent(Intent.ACTION_MAIN).putExtra(OpenChatLink.EXTRA_CHAT, "a".repeat(1_000_000)).putExtra("dev.locus.extra.OPEN_CHAT_TOKEN", "t".repeat(1_000_000)))
        assertTrue(savedBytes(state) < 10_000, "saved intents take ${savedBytes(state)} bytes")
    }

    @Test
    fun `intents that arrive during setup are each handled once it ends, in order`() = withShare { share ->
        val state = SavedStateHandle()
        val pending = PendingIntents(state)
        val handled = mutableListOf<String?>()
        val backStack = stack(OnboardingRoute)
        val job = launch { pending.handleEach { handled += it.action; AppIntents.handle(it, backStack, context, share) {} } }
        pending.offer(Intent(LaunchActions.WORKSPACE))
        runCurrent()
        // A widget tap while the first waits.
        pending.offer(Intent(LaunchActions.INSIGHTS))
        runCurrent()
        assertEquals(listOf<String?>(LaunchActions.WORKSPACE), handled)
        finishSetup(backStack)
        runCurrent()
        assertEquals(listOf<String?>(LaunchActions.WORKSPACE, LaunchActions.INSIGHTS), handled)
        assertEquals(AnalyticsRoute, backStack.last())
        job.cancel()
    }

    @Test
    fun `a long shared text waiting for setup survives the process dying whole, styled or not`() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("waiting-shares").toFile()
        try {
            val text = "line of the article \uD83C\uDF31\n".repeat(5_000)
            val state = SavedStateHandle()
            PendingIntents(state, WaitingShareFiles(dir)).offer(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, android.text.SpannableString(text) as CharSequence))
            assertTrue(savedBytes(state) < 300_000, "saved intents take ${savedBytes(state)} bytes")
            val handled = mutableListOf<Intent>()
            val job = launch { PendingIntents(afterProcessDeath(state), WaitingShareFiles(dir)).handleEach { handled += it } }
            runCurrent()
            assertEquals(text, WaitingShareFiles.text(handled.single(), Intent.EXTRA_TEXT))
            assertTrue(dir.listFiles().orEmpty().isEmpty(), "a handled share's file is deleted")
            job.cancel()
        } finally {
            dir.deleteRecursively()
        }
    }
}
