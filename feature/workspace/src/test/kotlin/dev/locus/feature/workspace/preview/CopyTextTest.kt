package dev.locus.feature.workspace.preview

import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.Tone
import dev.locus.core.markdown.files.PreviewKind
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Copy text in the viewer: the whole file or nothing, with a message where Android gives none. */
@RunWith(RobolectricTestRunner::class)
class CopyTextTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val said = mutableListOf<Pair<String, String?>>()
    private val feedback = object : LocusFeedback {
        override fun show(message: String, tone: Tone, action: String?, onAction: (() -> Unit)?, onDismiss: (() -> Unit)?) {
            said += message to action
        }
    }

    private fun copy(text: String, truncated: Boolean = false) {
        said.clear()
        clipboard.clearPrimaryClip()
        copyText(context, OpenFile("a/log.txt", File("a/log.txt"), text.length.toLong(), 0, PreviewKind.Text, text, truncated), feedback)
    }

    private val copied get() = clipboard.primaryClip?.getItemAt(0)?.text?.toString()

    @Test
    @Config(sdk = [36])
    fun `a file is copied whole, and Android says so`() {
        copy("hello")
        assertEquals("hello", copied)
        assertEquals(emptyList(), said)
    }

    @Test
    @Config(sdk = [31])
    fun `before Android 13 Locus says it was copied`() {
        copy("hello")
        assertEquals("hello", copied)
        assertEquals(listOf<Pair<String, String?>>("Copied" to null), said)
    }

    @Test
    @Config(sdk = [36])
    fun `a big or partly loaded file isn't copied, and offers Share`() {
        val offer = listOf<Pair<String, String?>>("log.txt is too big to copy. Share or export it instead." to "Share")
        copy("x".repeat(MAX_COPY_CHARS + 1))
        assertNull(copied)
        assertEquals(offer, said)
        copy("the beginning", truncated = true)
        assertNull(copied)
        assertEquals(offer, said)
    }
}
