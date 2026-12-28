package dev.locus.core.data.backup

import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.Message
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A reply's pictures in a chat's stored parts (docs/design/reply-pictures.md): read back whole, and nothing of them is what the model sees. */
class ReplyPicturesBackupTest {
    private fun json(vararg parts: Part) = ConversationRepository.json.encodeToString(ConversationRepository.partsSerializer, parts.toList())
    private val picture = ToolExtra.Picture(Part.Attachment("image-1.png", "image/png", "/files/connector-images/c/a.png", "image-1.png", 12, 3, 2))

    @Test
    fun `the part reads back as it was written`() {
        val part = Part.ReplyPictures(listOf(picture, ToolExtra.PictureNotShown(NotShownReason.ADDRESS_ONLY)))
        val read = ConversationRepository.json.decodeFromString(ConversationRepository.partsSerializer, json(Part.Text("A cat."), part))
        assertEquals(listOf(Part.Text("A cat."), part), read)
        assertEquals(part.pictures, Message("a", "c", Role.ASSISTANT, read, 0).replyPictures)
    }

    @Test
    fun `a change to a picture alone isn't one the model sees, its going is`() {
        val before = json(Part.Text("A cat."), Part.ReplyPictures(listOf(picture)))
        assertFalse(BackupParts.seenChanged(before, json(Part.Text("A cat."), Part.ReplyPictures(listOf(ToolExtra.PictureNotShown(NotShownReason.BROKEN))))))
        assertTrue(BackupParts.seenChanged(before, json(Part.Text("A cat."))))
    }
}
