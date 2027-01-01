package dev.locus.core.data.mcp

import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.integrations.publish.AiMarks
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.ToolExtra
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Which copy of a reply's picture is kept (docs/design/reply-pictures.md, "Checked and kept"). */
class ReplyPictureStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Its scaled copy is a tenth of the size each way; [turned]: its EXIF data said to turn it. */
    private class Decoder(private val turned: Boolean = false) : PictureDecoder {
        override fun size(bytes: ByteArray) = Pictures.size(bytes)
        override fun prepare(bytes: ByteArray, mimeType: String): PreparedImage {
            val (w, h) = Pictures.size(bytes)!!
            return PreparedImage(Pictures.png(w / 10, h / 10), "image/png", w / 10, h / 10, w, h, turned)
        }
    }

    private val root by lazy { tmp.newFolder("connector-images") }
    private fun images(max: Long) = ConnectorImages(root, McpPicturesTest.NoRows, maxChatBytes = max)

    /** A picture of 800 × 600 in a file of about [bytes]. */
    private fun picture(bytes: Int) = Base64.getEncoder().encodeToString(Pictures.png(800, 600).let { it.copyOf(it.size - 12) + filler(bytes) + it.takeLast(12) })
    private fun filler(bytes: Int) = java.nio.ByteBuffer.allocate(bytes + 12).putInt(bytes).put("IDAT".toByteArray()).array()

    private fun keep(max: Long = 100_000, turned: Boolean = false, bytes: Int = 20_000): ToolExtra =
        runBlocking { ReplyPictureStore(Decoder(turned), images(max)).keep("chat-1", picture(bytes), 1) }

    private fun size(extra: ToolExtra) = assertIs<ToolExtra.Picture>(extra).image.let { it.width to it.height }

    @Test
    fun `the original while the chat has space for it, then the scaled copy, then none`() {
        assertEquals(800 to 600, size(keep()))
        root.deleteRecursively()
        val scaled = keep(max = 10_000)
        assertEquals(80 to 60, size(scaled))
        val file = File((scaled as ToolExtra.Picture).image.path)
        assertEquals(scaled.image.sizeBytes, file.length())
        assertTrue(AiMarks.IPTC_AI in String(file.readBytes(), Charsets.ISO_8859_1))
        root.deleteRecursively()
        assertEquals(ToolExtra.PictureNotShown(NotShownReason.CHAT_FULL), keep(max = 100))
        assertTrue(root.walkTopDown().none { it.isFile })
    }

    @Test
    fun `a picture its EXIF data turns is kept as the upright copy`() {
        assertEquals(80 to 60, size(keep(turned = true)))
    }

    @Test
    fun `whatever is thrown while a copy is made costs that picture only`() = runBlocking {
        for ((thrown, reason) in listOf(IllegalStateException() to NotShownReason.BROKEN, OutOfMemoryError("fake") to NotShownReason.TOO_LARGE)) {
            val outcome = PictureIntake(Decoder(), images(100_000)) { _, _, _ -> throw thrown }.keep(picture(10), 1, "chat-1")
            assertEquals(reason, assertIs<PictureIntake.Outcome.NotShown>(outcome).reason)
        }
    }
}
