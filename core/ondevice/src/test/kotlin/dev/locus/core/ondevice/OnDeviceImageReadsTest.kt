package dev.locus.core.ondevice

import dev.locus.core.llm.AttachmentReader
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Photos go to an on-device model as bytes read through the reader the engines were given (#597), never as a path
 * LiteRT-LM opens itself: one the reader refuses (a link a Linux program put at its name) is named in the text instead.
 */
class OnDeviceImageReadsTest {
    private val tmp: File = Files.createTempDirectory("ondevice-images").toFile().canonicalFile
    private val real = File(tmp, "inbox/shot.png").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
    private val secret = File(tmp, "private/locus.db").apply { parentFile.mkdirs(); writeText("SECRET-ROW") }
    private val planted = File(tmp, "inbox/planted.png").also { Files.createSymbolicLink(it.toPath(), secret.toPath()) }

    @After
    fun cleanup() {
        tmp.deleteRecursively()
    }

    private fun photo(file: File) = Part.Attachment(file.name, "image/png", file.path, "inbox/${file.name}", file.length())

    private val message = Message("u", "c", Role.USER, listOf(Part.Text("look"), photo(real), photo(planted)), 0)

    @Test
    fun `photos are read through the reader, and one it refuses is only named`() {
        val asked = mutableListOf<Pair<String, Long>>()
        val reader = AttachmentReader { file, max -> asked += file.name to max; if (file == real) "checked".toByteArray() else null }
        val (images, others) = OnDeviceText.readImages(message, withImages = true, reader)
        assertEquals(listOf("shot.png"), images.map { it.first.name })
        assertEquals("checked", images.single().second.decodeToString())
        assertEquals(listOf("planted.png"), others.map { it.name })
        assertEquals(listOf("shot.png" to OnDeviceText.MAX_IMAGE_BYTES, "planted.png" to OnDeviceText.MAX_IMAGE_BYTES), asked)
        val note = OnDeviceText.userNote(message, images.map { it.first }, others)
        assertTrue("[Attached file: inbox/planted.png" in note, note)
    }

    @Test
    fun `without a reader given, a link at a photo's name is still refused`() {
        val (images, others) = OnDeviceText.readImages(message, withImages = true, AttachmentReader.NoFollow)
        assertEquals(listOf(byteArrayOf(1, 2, 3).toList()), images.map { it.second.toList() })
        assertEquals(listOf("planted.png"), others.map { it.name })
    }

    @Test
    fun `older messages send no pixels and read nothing`() {
        val (images, others) = OnDeviceText.readImages(message, withImages = false) { _, _ -> error("read") }
        assertTrue(images.isEmpty())
        assertEquals(2, others.size)
    }
}
