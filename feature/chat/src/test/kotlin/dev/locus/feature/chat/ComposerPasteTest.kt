package dev.locus.feature.chat

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pictures pasted into the composer, or inserted from the keyboard, are attached like picked ones
 * (docs/design/android-bridge.md, "Composer"); text still pastes as text, and other files are refused.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComposerPasteTest {

    @get:Rule val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val picture = Uri.parse("content://com.example.keyboard/sticker/42")

    @Before
    fun registerHost() {
        shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, ComponentActivity::class.java))
    }

    @After
    fun closeHost() {
        scenario?.close()
    }

    private class Box(val copying: Deferred<Int>) {
        val sent = mutableListOf<String>()
        val attached = mutableListOf<List<Uri>>()
        var text by mutableStateOf("")
    }

    private fun show(running: Boolean = false, copying: Deferred<Int> = CompletableDeferred(0)): Box {
        val box = Box(copying)
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        show(box, running)
        return box
    }

    private fun show(box: Box, running: Boolean = false) {
        val actions = ComposerActions(onAttach = { uris -> box.attached += uris; box.copying })
        scenario!!.onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    LocusComposer(
                        text = box.text, onTextChange = { t -> box.text = t }, settings = ComposerSettings(), actions = actions,
                        sheet = null, onSheet = {}, onSend = { box.sent += box.text }, running = running,
                    )
                }
            }
        }
    }

    private fun clip(vararg types: String, item: ClipData.Item) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData(ClipDescription("pasted", types), item))
    }

    private fun paste() {
        compose.onNodeWithTag(COMPOSER_TAG).performSemanticsAction(SemanticsActions.PasteText)
        compose.waitForIdle()
    }

    @Test
    fun `a pasted picture is attached and nothing lands in the box`() {
        val box = show()
        clip("image/png", item = ClipData.Item(picture))
        paste()
        assertEquals(listOf(listOf(picture)), box.attached)
        assertEquals("", box.text)
    }

    @Test
    fun `pasted text still goes into the box`() {
        val box = show()
        clip(ClipDescription.MIMETYPE_TEXT_PLAIN, item = ClipData.Item("water the beds"))
        paste()
        assertEquals("water the beds", box.text)
        assertTrue(box.attached.isEmpty())
    }

    @Test
    fun `a file that isn't a picture is neither attached nor pasted as its address`() {
        val box = show()
        clip("application/pdf", item = ClipData.Item(Uri.parse("content://dev.locus.test.files/report.pdf")))
        paste()
        assertTrue(box.attached.isEmpty())
        assertEquals("", box.text)
    }

    @Test
    fun `while Locus works a picture waits, as the + sheet does`() {
        val box = show(running = true)
        clip("image/png", item = ClipData.Item(picture))
        paste()
        assertTrue(box.attached.isEmpty())
        assertEquals("", box.text)
    }

    @Test
    fun `what each item of a paste becomes`() {
        assertEquals(PasteItem.Attach, pasteItemKind(picture, null, "image/gif", OWN))
        assertEquals(PasteItem.Attach, pasteItemKind(picture, "label", "image/jpeg", OWN))
        assertEquals(PasteItem.Text, pasteItemKind(null, "hello", null, OWN))
        assertEquals(PasteItem.Text, pasteItemKind(picture, "https://example.com/a", "application/octet-stream", OWN))
        assertEquals(PasteItem.Text, pasteItemKind(picture, null, "text/plain", OWN))
        assertEquals(PasteItem.Refuse, pasteItemKind(picture, null, "video/mp4", OWN))
        assertEquals(PasteItem.Refuse, pasteItemKind(picture, null, null, OWN))
    }

    @Test
    fun `a file address or one of Locus's own is never attached, whatever type it claims`() {
        val box = show()
        val database = Uri.parse("file:///data/data/${context.packageName}/databases/locus.db")
        val own = Uri.parse("content://${context.packageName}.fileprovider/files/databases/locus.db")
        clip("image/png", item = ClipData.Item(database))
        paste()
        clip("image/png", item = ClipData.Item(own))
        paste()
        assertTrue(box.attached.isEmpty())
        assertEquals("", box.text)
    }

    @Test
    fun `only another app's content address may be attached or read as text`() {
        val file = Uri.parse("file:///data/data/dev.locus/databases/locus.db")
        assertEquals(PasteItem.Refuse, pasteItemKind(file, null, "image/png", OWN))
        assertEquals(PasteItem.Refuse, pasteItemKind(file, null, "text/plain", OWN))
        assertEquals(PasteItem.Refuse, pasteItemKind(Uri.parse("content://dev.locus.fileprovider/x.png"), null, "image/png", OWN))
        assertEquals(PasteItem.Refuse, pasteItemKind(Uri.parse("content://dev.locus.workspace/document/a.png"), null, "image/png", OWN))
        // The item's own text is pasted; its address is never read.
        assertEquals(PasteItem.Text, pasteItemKind(file, "a note", "image/png", OWN))
        assertEquals(PasteItem.Attach, pasteItemKind(picture, null, "image/png", OWN))
    }

    @Test
    fun `a picture's type comes from its provider, else from the clip`() {
        val description = ClipDescription("k", arrayOf("text/plain", "image/webp"))
        val item = ClipData.Item(picture)
        assertEquals("image/jpeg", pastedMime(item, description) { "image/jpeg" })
        assertEquals("image/webp", pastedMime(item, description) { null })
        assertEquals("image/webp", pastedMime(item, description) { throw SecurityException("no grant") })
        assertEquals(null, pastedMime(ClipData.Item("text"), description) { "image/png" })
    }

    @Test
    fun `the box takes text set from outside but not the echo of its own typing`() {
        val sync = ComposerTextSync()
        // Typed "a" then "ab" before the caller caught up.
        assertTrue(sync.typed("a", caller = ""))
        assertTrue(sync.typed("ab", caller = ""))
        assertFalse(sync.external("a", box = "ab"))
        assertFalse(sync.external("ab", box = "ab"))
        // Sent: the caller empties the box.
        assertTrue(sync.external("", box = "ab"))
        assertFalse(sync.typed("", caller = ""))
        // An earlier value set again from outside, once its echo has passed, is taken.
        assertTrue(sync.typed("x", caller = ""))
        assertFalse(sync.external("x", box = "x"))
        assertTrue(sync.external("a", box = "x"))
    }

    @Test
    fun `importing counts the files that couldn't be read and keeps the rest`() = runTest {
        val uris = listOf(Uri.parse("content://a/1"), Uri.parse("content://a/2"), Uri.parse("content://a/3"))
        val (done, failed) = importEach(uris) { u -> if (u.lastPathSegment == "2") throw SecurityException("revoked") else u.lastPathSegment }
        assertEquals(listOf("1", "3"), done)
        assertEquals(1, failed)
        // Cancelled at the third: the ones already in go.
        val dropped = mutableListOf<String?>()
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            importEach(uris, { dropped += it }) { u -> if (u.lastPathSegment == "3") throw kotlinx.coroutines.CancellationException("left") else u.lastPathSegment }
        }
        assertEquals(listOf<String?>("1", "2"), dropped)
    }

    private companion object {
        const val OWN = "dev.locus"
    }

    @Test
    fun `Send waits for a file that is still copied in, also after the phone turns`() {
        val box = show(copying = CompletableDeferred())
        clip("image/png", item = ClipData.Item(picture))
        paste()
        box.text = "What is this?"
        compose.waitForIdle()
        val waiting = context.getString(R.string.chat_composer_send_waits)
        compose.onNodeWithContentDescription(waiting).assertIsNotEnabled()
        scenario!!.recreate()
        show(box)
        compose.onNodeWithContentDescription(waiting).assertIsNotEnabled()

        (box.copying as CompletableDeferred).complete(0)
        compose.waitForIdle()
        compose.onNodeWithContentDescription(context.getString(R.string.chat_composer_send)).assertIsEnabled().performClick()
        assertEquals(listOf("What is this?"), box.sent)
    }

    @Test
    fun `cancelling a file that never comes lets Send go on without it, while its read still hangs`() {
        // Cancelled, but not ended: a blocking read can't be.
        val hanging = CompletableDeferred<Int>()
        val stuck = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).async {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { hanging.await() }
        }
        val box = show(copying = stuck)
        clip("image/png", item = ClipData.Item(picture))
        paste()
        box.text = "What is this?"
        compose.waitForIdle()
        compose.onNodeWithContentDescription(context.getString(R.string.chat_composer_send_waits)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(context.getString(R.string.chat_screen_cancel)).performClick()
        compose.waitForIdle()
        assertTrue(stuck.isCancelled && !stuck.isCompleted)
        compose.onNodeWithContentDescription(context.getString(R.string.chat_composer_send)).assertIsEnabled().performClick()
        assertEquals(listOf("What is this?"), box.sent)
        // It ends after all: nothing is counted twice.
        hanging.complete(0)
        compose.waitForIdle()
        compose.onNodeWithContentDescription(context.getString(R.string.chat_screen_cancel)).assertDoesNotExist()
    }

    @Test
    fun `a message to a running task doesn't wait for files, which never go with it`() {
        val box = show(running = true, copying = CompletableDeferred())
        clip("image/png", item = ClipData.Item(picture))
        paste()
        box.text = "Use the other branch"
        compose.waitForIdle()
        compose.onNodeWithContentDescription(context.getString(R.string.chat_composer_send_waits)).assertDoesNotExist()
    }

    @Test
    fun `the count of files being copied outlives the screen that asked, and a failure is told once`() {
        val imports = ComposerImports()
        val copying = CompletableDeferred<Int>()
        var attached = 0
        imports.track(3, copying) { attached++ }
        assertEquals(3, imports.importing.value)
        copying.complete(1)
        assertEquals(0, imports.importing.value)
        assertEquals(1, imports.failed.value)
        assertEquals(0, attached)
        imports.failedShown()
        imports.track(1, CompletableDeferred(0)) { attached++ }
        assertEquals(0 to 1, imports.failed.value to attached)
    }

    @Test
    fun `a camera photo's file goes when it was cancelled or copied in, and stays when the copy failed`() {
        val shot = mutableStateOf<String?>(null)
        fun take(): java.io.File {
            val uri = CameraCapture.newPhotoUri(context)
            shot.value = uri.toString()
            return java.io.File(context.cacheDir, "camera/" + uri.lastPathSegment).apply { writeText("jpeg") }
        }
        val cancelled = take()
        attachShot(context, false, shot) { error("nothing to attach") }
        assertFalse(cancelled.exists())

        val kept = take()
        var given = emptyList<Uri>()
        attachShot(context, true, shot) { given = it }
        assertTrue(kept.exists())
        val imports = ComposerImports()
        imports.track(1, CompletableDeferred(1)) { CameraCapture.discard(context, given) }
        assertTrue(kept.exists())
        imports.track(1, CompletableDeferred(0)) { CameraCapture.discard(context, given) }
        assertFalse(kept.exists())
        // Someone else's file is never touched.
        CameraCapture.discard(context, listOf(picture))
    }

    @Test
    fun `a day-old camera photo is swept, a new one is not`() {
        val dir = java.io.File(context.cacheDir, "camera").apply { mkdirs() }
        val old = java.io.File(dir, "photo-1.jpg").apply { writeText("a"); setLastModified(System.currentTimeMillis() - 2 * 86_400_000L) }
        val fresh = java.io.File(dir, "photo-2.jpg").apply { writeText("b") }
        CameraCapture.sweep(context)
        assertFalse(old.exists())
        assertTrue(fresh.exists())
    }

    @Test
    fun `a coding agent's Send waits for files, but Stop keeps its place while the box is empty`() {
        val busy = agentComposerFlags(enabled = true, busy = true, filled = false, importing = true, canListen = true)
        assertFalse(busy.waitsForFiles || busy.canSend)
        val typed = agentComposerFlags(enabled = true, busy = true, filled = true, importing = true, canListen = true)
        assertTrue(typed.waitsForFiles && !typed.canSend)
        assertTrue(agentComposerFlags(enabled = true, busy = false, filled = false, importing = true, canListen = true).waitsForFiles)
        assertTrue(agentComposerFlags(enabled = true, busy = true, filled = true, importing = false, canListen = true).canSend)
    }
}
