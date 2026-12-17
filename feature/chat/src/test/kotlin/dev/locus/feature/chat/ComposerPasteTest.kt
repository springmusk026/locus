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
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusTheme
import kotlinx.coroutines.CompletableDeferred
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

    private class Box {
        val attached = mutableListOf<List<Uri>>()
        var text by mutableStateOf("")
    }

    private fun show(running: Boolean = false): Box {
        val box = Box()
        val actions = ComposerActions(onAttach = { uris -> box.attached += uris; CompletableDeferred(0) })
        scenario = ActivityScenario.launch(ComponentActivity::class.java).onActivity {
            it.setContent {
                LocusTheme(darkTheme = false) {
                    LocusComposer(
                        text = box.text, onTextChange = { t -> box.text = t }, settings = ComposerSettings(), actions = actions,
                        sheet = null, onSheet = {}, onSend = {}, running = running,
                    )
                }
            }
        }
        return box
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
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            importEach(uris) { throw kotlinx.coroutines.CancellationException("left") }
        }
    }

    private companion object {
        const val OWN = "dev.locus"
    }
}
