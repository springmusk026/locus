package dev.locus.core.data.mcp

import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.llm.Support
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.ToolExtra
import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An MCP result's pictures: checked as untrusted input, kept per chat, and sent only to a model that sees images. */
class McpPicturesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val sized = AtomicInteger()
    private val prepared = AtomicInteger()

    /** Reads a PNG's size from its header and "prepares" a picture as its own bytes; [failWith] makes preparing throw. */
    private var failWith: Throwable? = null
    private val decoder = object : PictureDecoder {
        override fun size(bytes: ByteArray): Pair<Int, Int>? {
            sized.incrementAndGet()
            return Pictures.size(bytes)
        }

        override fun prepare(bytes: ByteArray, mimeType: String): PreparedImage {
            prepared.incrementAndGet()
            failWith?.let { throw it }
            val (w, h) = Pictures.size(bytes) ?: (8 to 8)
            return PreparedImage(bytes, if (mimeType == "image/png") "image/png" else "image/jpeg", w, h)
        }
    }

    private val root by lazy { tmp.newFolder("connector-images") }
    private fun store(max: Long = ConnectorImages.MAX_CHAT_BYTES) = ConnectorImages(root, NoRows, maxChatBytes = max)
    private fun pictures(store: ConnectorImages? = store()) = McpPictures(decoder, store)
    private fun call(vision: Support, chat: String = "chat-1") = ToolCallContext(chat, "c1", 0, null, vision = vision)
    private fun image(bytes: ByteArray, label: String = "image/png") = ImageContent(Base64.getEncoder().encodeToString(bytes), label)

    @Test
    fun `a model that sees images gets the picture with the text, kept under the chat`() = runBlocking {
        val reply = pictures().read(listOf(TextContent("Here is the chart"), image(Pictures.png(800, 600))), call(Support.YES))
        assertEquals("Here is the chart\n[Image 1: image-1.png, 800×600]", reply.text)
        assertEquals(McpPictureText.SENT_NOTE, reply.note)
        assertTrue(reply.extras.isEmpty())
        val kept = reply.images.single()
        assertEquals("image-1.png", kept.name)
        assertEquals("image/png", kept.mimeType)
        assertEquals(File(root, "chat-1"), File(kept.path).parentFile)
        assertTrue(Regex("[0-9a-f]{64}\\.png").matches(File(kept.path).name), kept.path)
        assertFalse(File(kept.path).canWrite())
    }

    @Test
    fun `for a model that can't or may not see images, the picture is the user's alone`() = runBlocking {
        for (vision in listOf(Support.NO, Support.UNKNOWN)) {
            val reply = pictures().read(listOf(image(Pictures.png(40, 30))), call(vision))
            assertTrue(reply.images.isEmpty(), "$vision")
            val only = reply.extras.single() as ToolExtra.Picture
            assertEquals("image-1.png", only.image.name)
            assertEquals("[Image 1: image-1.png, 40×30. Shown to the user, not to you.]", reply.text)
            assertEquals("", reply.note)
        }
    }

    @Test
    fun `text alone reads exactly as it did`() = runBlocking {
        val blocks = listOf(TextContent("one"), TextContent("two"))
        val reply = pictures().read(blocks, call(Support.YES))
        // What McpCall built before pictures were read.
        assertEquals("one\ntwo", reply.text)
        assertEquals("", reply.note)
        assertTrue(reply.images.isEmpty() && reply.extras.isEmpty())
        assertEquals(0, sized.get())
    }

    @Test
    fun `the type comes from the bytes, never the label`() = runBlocking {
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><text>hi</text></svg>".toByteArray()
        val html = "<!doctype html><script>alert(1)</script>".toByteArray()
        val bmp = byteArrayOf('B'.code.toByte(), 'M'.code.toByte()) + ByteArray(40)
        val reply = pictures().read(
            listOf(image(svg, "image/png"), image(html, "image/png"), image(bmp, "image/bmp"), image(Pictures.png(10, 10), "text/html")),
            call(Support.YES),
        )
        assertEquals(List(3) { ToolExtra.PictureNotShown(NotShownReason.UNSUPPORTED) }, reply.extras)
        assertEquals("image/png", reply.images.single().mimeType)
        assertEquals("image-4.png", reply.images.single().name)
        assertTrue("[Image 1: not shown, a type Locus doesn't show (it shows PNG, JPEG, GIF and WebP).]" in reply.text, reply.text)
        // Nothing that isn't one of the four types was handed to the decoder.
        assertEquals(1, sized.get())
    }

    @Test
    fun `a picture with too many pixels is refused from its header, before its pixels are decoded`() = runBlocking {
        val reply = pictures().read(listOf(image(Pictures.png(10_000, 10_000))), call(Support.YES))
        assertEquals(listOf(ToolExtra.PictureNotShown(NotShownReason.TOO_LARGE)), reply.extras)
        assertEquals(1, sized.get())
        assertEquals(0, prepared.get())
        assertEquals("[Image 1: not shown, larger than 10 MB or 50 million pixels.]", reply.text)
    }

    @Test
    fun `base64 over the size is refused by its length, without decoding it`() = runBlocking {
        // Not base64 at all: decoded, it would be "can't be read" instead.
        val huge = ImageContent("!".repeat(McpPictures.MAX_BASE64_CHARS + 4), "image/png")
        val reply = pictures().read(listOf(huge), call(Support.YES))
        assertEquals(listOf(ToolExtra.PictureNotShown(NotShownReason.TOO_LARGE)), reply.extras)
        assertEquals(0, sized.get())
    }

    @Test
    fun `broken base64 and undecodable bytes can't be read, and the rest still shows`() = runBlocking {
        failWith = null
        val bad = pictures().read(listOf(ImageContent("@@not base64@@", "image/png"), TextContent("after"), image(Pictures.png(5, 5))), call(Support.YES))
        assertEquals(listOf(ToolExtra.PictureNotShown(NotShownReason.BROKEN)), bad.extras)
        assertEquals(1, bad.images.size)
        assertEquals("[Image 1: not shown, it can't be read.]\nafter\n[Image 2: image-2.png, 5×5]", bad.text)

        failWith = IllegalStateException("decoder gave up")
        val undecodable = pictures().read(listOf(image(Pictures.png(5, 5))), call(Support.YES))
        assertEquals(listOf(ToolExtra.PictureNotShown(NotShownReason.BROKEN)), undecodable.extras)
    }

    @Test
    fun `running out of memory on one picture costs that picture only`() = runBlocking {
        failWith = OutOfMemoryError("fake")
        val reply = pictures().read(listOf(TextContent("text stays"), image(Pictures.png(5, 5))), call(Support.YES))
        assertEquals(listOf(ToolExtra.PictureNotShown(NotShownReason.TOO_LARGE)), reply.extras)
        assertTrue(reply.text.startsWith("text stays\n"), reply.text)
    }

    @Test
    fun `past four pictures the rest aren't decoded`() = runBlocking {
        val reply = pictures().read((1..6).map { image(Pictures.png(it, it)) }, call(Support.YES))
        assertEquals(4, reply.images.size)
        assertEquals(List(2) { ToolExtra.PictureNotShown(NotShownReason.TOO_MANY) }, reply.extras)
        assertEquals(4, sized.get())
        assertTrue("[Image 6: not shown, more than 4 pictures in one result.]" in reply.text, reply.text)
    }

    @Test
    fun `a chat's space is bounded, and a call outside a chat keeps nothing`() = runBlocking {
        val full = pictures(store(max = 10)).read(listOf(image(Pictures.png(5, 5))), call(Support.YES))
        assertEquals(listOf(ToolExtra.PictureNotShown(NotShownReason.CHAT_FULL)), full.extras)
        assertEquals("[Image 1: not shown, this chat's space for pictures is full.]", full.text)
        val nowhere = pictures().read(listOf(image(Pictures.png(5, 5))), null)
        assertEquals(listOf(ToolExtra.PictureNotShown(NotShownReason.STORAGE_FULL)), nowhere.extras)
        // A chat id that isn't one never becomes a folder.
        val odd = pictures().read(listOf(image(Pictures.png(5, 5))), call(Support.YES, chat = "../escape"))
        assertEquals(listOf(ToolExtra.PictureNotShown(NotShownReason.STORAGE_FULL)), odd.extras)
        assertFalse(File(root.parentFile, "escape").exists())
    }

    @Test
    fun `past the context's budget a picture is the user's, decided once, and the note says why`() = runBlocking {
        val budget = dev.locus.core.agent.ConnectorPictureBudget(dev.locus.core.model.ConnectorPictures.MAX_IN_CONTEXT - 1, 0)
        val ctx = ToolCallContext("chat-1", "c1", 0, null, vision = Support.YES, pictures = budget)
        val reply = pictures().read(listOf(image(Pictures.png(5, 5)), image(Pictures.png(6, 6))), ctx)
        assertEquals(1, reply.images.size)
        assertEquals("image-2.png", (reply.extras.single() as ToolExtra.Picture).image.name)
        assertEquals(
            "[Image 1: image-1.png, 5×5]\n[Image 2: image-2.png, 6×6. Shown to the user, not to you: this chat already holds 20 pictures or 15 MB of them from servers, as many as Locus sends.]",
            reply.text,
        )
        // Bytes count too.
        val full = dev.locus.core.agent.ConnectorPictureBudget(0, dev.locus.core.model.ConnectorPictures.MAX_BYTES_IN_CONTEXT)
        val bytes = pictures().read(listOf(image(Pictures.png(7, 7))), ToolCallContext("chat-1", "c1", 0, null, vision = Support.YES, pictures = full))
        assertTrue(bytes.images.isEmpty())
        assertTrue(bytes.extras.single() is ToolExtra.Picture)
    }

    @Test
    fun `files, sounds and links are named in words for now`() = runBlocking {
        val blocks: List<ContentBlock> = listOf(
            AudioContent(Base64.getEncoder().encodeToString(byteArrayOf(1, 2)), "audio/wav"),
            ResourceLink(name = "report", uri = "file:///report.pdf"),
        )
        val reply = pictures().read(blocks, call(Support.YES))
        assertEquals("[A sound the server returned; not shown]\n[A link the server returned; not shown]", reply.text)
    }

    internal object NoRows : KeptPictureRows {
        override suspend fun existing(chatIds: List<String>) = chatIds.toSet()
        override suspend fun mentioning(fragment: String) = emptyList<String>()
    }
}

/** Small real picture headers for tests. */
internal object Pictures {
    /** A PNG [w]×[h]: its signature, a real IHDR and IEND, no pixel data (enough to read its size). */
    fun png(w: Int, h: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = java.nio.ByteBuffer.allocate(13).putInt(w).putInt(h).put(8).put(6).put(0).put(0).put(0).array()
        chunk(out, "IHDR", ihdr)
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun chunk(out: java.io.ByteArrayOutputStream, type: String, data: ByteArray) {
        out.write(java.nio.ByteBuffer.allocate(4).putInt(data.size).array())
        val crc = java.util.zip.CRC32().apply { update(type.toByteArray()); update(data) }
        out.write(type.toByteArray())
        out.write(data)
        out.write(java.nio.ByteBuffer.allocate(4).putInt(crc.value.toInt()).array())
    }

    /** A PNG's size from its IHDR; null for anything else. */
    fun size(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 24 || bytes[1] != 0x50.toByte()) return null
        val b = java.nio.ByteBuffer.wrap(bytes, 16, 8)
        return b.int to b.int
    }
}
