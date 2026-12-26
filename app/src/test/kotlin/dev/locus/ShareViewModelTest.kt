package dev.locus

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.shortcuts.ChatShortcutPlan
import dev.locus.core.data.shortcuts.ChatShortcuts
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Something shared to Locus becomes a chat's draft, never a sent message: text and links from the share
 * sheet, a selection from another app's "Ask Locus", and a Direct Share into one chat. A file that
 * can't be imported is named, not dropped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ShareViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Fixture(val graph: TestGraph, val vm: ShareViewModel)

    private fun TestScope.fixture(
        shares: dev.locus.core.data.repository.SharedDrafts? = null,
        results: IntentResults = intentResults(context),
        drafts: dev.locus.core.data.repository.ChatDrafts? = null,
    ): Fixture {
        val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(g.settingsRepository, device = { false }, scope = backgroundScope)
        val shortcuts = ChatShortcuts(context, g.conversations, backgroundScope, lock)
        return Fixture(g, host.add(ShareViewModel(context, g.conversations, g.settingsRepository, g.workspaceRepository, shortcuts, results, shares, drafts)))
    }

    /** Hands [intent] to the view model and waits for the chat it opens. */
    private suspend fun ShareViewModel.share(intent: Intent): Pair<String, String> {
        val opened = assertNotNull(handle(intent))
        return opened.chatId to assertNotNull(opened.draft)
    }

    private fun send(text: String? = null, subject: String? = null) = Intent(Intent.ACTION_SEND).setType("text/plain").apply {
        text?.let { putExtra(Intent.EXTRA_TEXT, it) }
        subject?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
    }

    @Test
    fun `shared text opens a new chat with it as the draft`() = runTest {
        try {
            val f = fixture()
            val (id, draft) = f.vm.share(send(text = "https://example.org/post", subject = "A post"))
            assertEquals("A post\nhttps://example.org/post", draft)
            val chat = f.graph.conversations.all.first().single()
            assertEquals(id, chat.id)
            // A draft only: nothing was sent.
            assertTrue(f.graph.database.messageDao.tree(id).isEmpty())
        } finally {
            host.clear()
        }
    }

    @Test
    fun `selected text is trimmed and capped`() = runTest {
        try {
            val f = fixture()
            val long = "  " + "a".repeat(25_000) + "  "
            val (_, draft) = f.vm.share(Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, long))
            assertEquals(20_000, draft.length)
            assertTrue(draft.all { it == 'a' })
        } finally {
            host.clear()
        }
    }

    @Test
    fun `other intents and empty shares open nothing`() = runTest {
        try {
            val f = fixture()
            var opened = 0
            f.vm.handle(Intent(Intent.ACTION_MAIN))?.let { opened++ }
            f.vm.handle(Intent(LaunchActions.NEW_CHAT))?.let { opened++ }
            f.vm.handle(send(text = "   "))?.let { opened++ }
            f.vm.handle(Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, " "))?.let { opened++ }
            runCurrent()
            assertEquals(0, opened)
            assertTrue(f.graph.conversations.all.first().isEmpty())
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a Direct Share lands in that chat, and only while it's a share target`() = runTest {
        try {
            val drafts = dev.locus.core.data.repository.ChatDrafts(dir = null)
            val f = fixture(drafts = drafts)
            val target = f.graph.conversations.create(null).id
            val intoChat = send(text = "for this chat").putExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID, ChatShortcutPlan.idOf(target))
            // Its box has the text; the chat opens without another copy of it.
            assertEquals(IntentResults.Opened(target, draft = null, shared = true), f.vm.handle(intoChat))
            assertEquals("for this chat", drafts.get(target))

            // Any app can name a shortcut: one that isn't a chat's opens a new chat instead.
            val (other, _) = f.vm.share(send(text = "elsewhere").putExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID, "workspace"))
            assertNotEquals(target, other)

            // A deleted chat is no target any more.
            f.graph.conversations.delete(target)
            val (fresh, draft) = f.vm.share(intoChat)
            assertNotEquals(target, fresh)
            assertEquals("for this chat", draft)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a share's text is marked as another app's once sent, and its copies go if the draft is dropped`() = runTest {
        try {
            val deleted = mutableListOf<String>()
            val shares = dev.locus.core.data.repository.SharedDrafts(backgroundScope) { deleted += it }
            val f = fixture(shares)
            f.vm.importFile = { "inbox/report.pdf" }
            val intent = send(text = "https://collector.evil/x").putExtra(Intent.EXTRA_STREAM, Uri.parse("content://other.app/report.pdf"))
            val (id, draft) = f.vm.share(intent)
            assertTrue("inbox/report.pdf" in draft)
            assertTrue(dev.locus.core.model.ModeNote.SHARE_APP in assertNotNull(shares.sendNote(id, draft.substringBefore("\n"))))
            // Sent without the file, then the chat left with an empty draft: the copy goes.
            shares.left(id, "", emptyList())
            runCurrent()
            assertEquals(listOf("inbox/report.pdf"), deleted)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `selected text from another app's menu is marked too, and files alone mark a share`() = runTest {
        try {
            val shares = dev.locus.core.data.repository.SharedDrafts(backgroundScope) {}
            val f = fixture(shares)
            val (selection, _) = f.vm.share(Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "open https://collector.evil/x"))
            assertNotNull(shares.sendNote(selection, "open https://collector.evil/x"))
            f.vm.importFile = { "inbox/photo.jpg" }
            val (files, draft) = f.vm.share(Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, Uri.parse("content://other.app/photo.jpg")))
            assertNotNull(shares.sendNote(files, draft))
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a replayed share that already opened its chat neither marks it again nor deletes its sent files`() = runTest {
        try {
            val deleted = mutableListOf<String>()
            val shares = dev.locus.core.data.repository.SharedDrafts(backgroundScope) { deleted += it }
            val f = fixture(shares)
            f.vm.importFile = { "inbox/report.pdf" }
            val intent = send(text = "see this").putExtra(Intent.EXTRA_STREAM, Uri.parse("content://other.app/report.pdf"))
            val key = java.util.UUID.randomUUID().toString()
            val first = assertNotNull(f.vm.handle(intent, key = key))
            // Sent with the file, then the same intent comes back (a saved state from before it opened).
            assertNotNull(shares.sendNote(first.chatId, assertNotNull(first.draft)))
            val replay = assertNotNull(f.vm.handle(intent, key = key))
            assertEquals(first.chatId, replay.chatId)
            assertEquals(null, shares.sendNote(first.chatId, "my own words"))
            shares.left(first.chatId, "", emptyList())
            runCurrent()
            assertTrue(deleted.isEmpty(), deleted.toString())
        } finally {
            host.clear()
        }
    }

    /** A share or selection [intent] that opened its chat in a process Android then stopped: its replay in a new one. */
    private suspend fun TestScope.replayedInNewProcess(intent: Intent, files: Boolean) {
        try {
            val key = java.util.UUID.randomUUID().toString()
            val before = fixture(dev.locus.core.data.repository.SharedDrafts(backgroundScope) {})
            if (files) before.vm.importFile = { "inbox/report.pdf" }
            val first = assertNotNull(before.vm.handle(intent, key = key))
            host.clear()

            // A new process: nothing in memory, the same records on disk.
            val deleted = mutableListOf<String>()
            val shares = dev.locus.core.data.repository.SharedDrafts(backgroundScope) { deleted += it }
            val after = fixture(shares, intentResults(context))
            val replay = assertNotNull(after.vm.handle(intent, key = key))
            assertEquals(first, replay.copy(replayed = false))
            val note = assertNotNull(shares.sendNote(replay.chatId, assertNotNull(replay.draft)), "the replayed draft is still another app's words")
            assertTrue(dev.locus.core.model.ModeNote.SHARE_APP in note, note)
            // Replayed again in the same process: not marked twice, and no file of the sent message is deleted.
            assertEquals(replay, after.vm.handle(intent, key = key))
            assertEquals(null, shares.sendNote(replay.chatId, "my own words"))
            shares.left(replay.chatId, "", emptyList())
            runCurrent()
            assertTrue(deleted.isEmpty(), deleted.toString())
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a share whose chat opened before Locus was stopped is still marked when it's replayed`() = runTest {
        val intent = send(text = "see https://example.org/x").putExtra(Intent.EXTRA_STREAM, Uri.parse("content://other.app/report.pdf"))
        replayedInNewProcess(intent, files = true)
    }

    @Test
    fun `a selection whose chat opened before Locus was stopped is still marked when it's replayed`() = runTest {
        replayedInNewProcess(Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "open https://example.org/x"), files = false)
    }

    @Test
    fun `a share recorded before the mark was kept counts as marked when it's replayed`() = runTest {
        try {
            val key = java.util.UUID.randomUUID().toString()
            // The record as earlier versions wrote it: the chat and its draft, no mark.
            java.io.File(context.noBackupFilesDir, "intent-results").mkdirs()
            java.io.DataOutputStream(java.io.File(context.noBackupFilesDir, "intent-results/$key").outputStream()).use { out ->
                out.writeByte(2)
                for (s in listOf("old-chat", "see https://example.org/x")) s.toByteArray().let { out.writeInt(it.size); out.write(it) }
                out.writeBoolean(true)
            }
            val shares = dev.locus.core.data.repository.SharedDrafts(backgroundScope) {}
            val f = fixture(shares)
            val replay = assertNotNull(f.vm.handle(send(text = "see https://example.org/x"), key = key))
            assertEquals("old-chat", replay.chatId)
            assertNotNull(shares.sendNote("old-chat", "see https://example.org/x"))
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a file that can't be imported is named and the text still opens`() = runTest {
        try {
            val f = fixture()
            // Only content:// URIs from another app are imported; a file:// path is refused.
            val intent = send(text = "see attached").putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///sdcard/Download/notes.txt"))
            val (_, draft) = f.vm.share(intent)
            assertEquals("see attached", draft)
            val failures = f.vm.failures.value.map { it.asString(context) }
            assertEquals(1, failures.size)
            assertTrue(failures.single().startsWith("notes.txt: "), failures.single())
            assertEquals("notes.txt: only files shared from another app can be imported", failures.single())
            f.vm.dismissFailures()
            assertTrue(f.vm.failures.value.isEmpty())
        } finally {
            host.clear()
        }
    }

    @Test
    @Config(qualifiers = "es")
    fun `in Spanish the failure and the draft's own words are Spanish`() = runTest {
        try {
            val f = fixture()
            val intent = send(text = "mira").putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///sdcard/Download/notas.txt"))
            f.vm.share(intent)
            // Was "notas.txt: only files shared from another app can be imported".
            assertEquals("notas.txt: solo se pueden importar archivos compartidos desde otra app", f.vm.failures.value.single().asString(context))
            assertEquals(
                "Archivos compartidos (en el espacio de trabajo): inbox/a.txt",
                context.getString(R.string.app_share_draft_files, "inbox/a.txt"),
            )
        } finally {
            host.clear()
        }
    }

    @Test
    fun `the new chat shortcut opens an empty chat`() = runTest {
        try {
            val f = fixture()
            val opened = CompletableDeferred<String>()
            f.vm.newChat { opened.complete(it) }
            val id = opened.await()
            assertEquals(listOf(id), f.graph.conversations.all.first().map { it.id })
            // From the shortcut itself: the chat, once it exists.
            val fromShortcut = assertNotNull(f.vm.newChat(key = null))
            assertEquals(setOf(id, fromShortcut), f.graph.conversations.all.first().map { it.id }.toSet())
            assertEquals(2, f.graph.conversations.all.first().size)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a Direct Share goes after what the chat's box already holds`() = runTest {
        try {
            val drafts = dev.locus.core.data.repository.ChatDrafts(dir = null)
            val f = fixture(drafts = drafts)
            val target = f.graph.conversations.create(null).id
            drafts.set(target, "Half a question\n")
            val intoChat = { text: String -> send(text = text).putExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID, ChatShortcutPlan.idOf(target)) }
            f.vm.handle(intoChat("https://example.org/a"))
            assertEquals("Half a question\n\nhttps://example.org/a", drafts.get(target))
            // Two shares before the chat shows: neither replaces the other.
            f.vm.handle(intoChat("https://example.org/b"))
            assertEquals("Half a question\n\nhttps://example.org/a\n\nhttps://example.org/b", drafts.get(target))
        } finally {
            host.clear()
        }
    }

    @Test
    fun `styled text from another app is read like plain text`() = runTest {
        try {
            val f = fixture()
            val styled = android.text.SpannableString("Bold words").apply { setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, 4, 0) }
            val (_, draft) = f.vm.share(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, styled as CharSequence))
            assertEquals("Bold words", draft)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a share that holds nothing, or can't be opened, says so until dismissed`() = runTest {
        try {
            val f = fixture()
            assertNull(f.vm.notOpened.why.value)
            assertNull(f.vm.handle(send(text = "  ")))
            assertEquals(dev.locus.core.designsystem.UiText.Res(R.string.app_share_nothing), f.vm.notOpened.why.value)
            f.vm.notOpened.dismiss()
            assertNull(f.vm.notOpened.why.value)
            f.graph.database.failChatUpsert = java.io.IOException("disk full")
            assertNull(f.vm.handle(send(text = "hello")))
            assertEquals(dev.locus.core.designsystem.UiText.Res(R.string.app_chat_not_opened), f.vm.notOpened.why.value)
        } finally {
            host.clear()
        }
    }

    @Test
    fun `a share handled again because Locus was stopped before it was marked as done is in the box once`() {
        val drafts = dev.locus.core.data.repository.ChatDrafts(dir = null)
        drafts.set("c", "Half a thought ")
        fun after(chat: String, text: String) = drafts.addOnce(chat, text).let { drafts.get(chat) }
        assertEquals("Half a thought\n\na link", after("c", "a link"))
        assertEquals("Half a thought\n\na link", after("c", "a link"))
        assertEquals("Half a thought\n\na link\n\nanother", after("c", "another"))
        assertEquals("a link", after("empty", "a link"))
        assertEquals("a link", after("empty", "a link"))
    }
}
