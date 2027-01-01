package dev.locus.feature.chat

import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.repository.AttachmentFiles
import dev.locus.core.integrations.publish.PublishPage
import dev.locus.core.model.Branch
import dev.locus.core.model.Message
import dev.locus.core.model.NotShownReason
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolExtra
import dev.locus.feature.chat.voice.VoiceWords
import dev.locus.feature.chat.voice.voiceView
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A reply's pictures in the chat, its export, its page and voice mode (docs/design/reply-pictures.md). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class ReplyPicturesChatTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private val cat = Part.Attachment("image-1.png", "image/png", "/files/connector-images/c/a.png", "image-1.png", 12, 300, 200)
    private val shown = ToolExtra.Picture(cat)
    private fun msg(id: String, role: Role, vararg parts: Part) = Message(id, "c", role, parts.toList(), 0)
    private val question = msg("u", Role.USER, Part.Text("Draw a cat"))
    private val pictureOnly = msg("a", Role.ASSISTANT, Part.ReplyPictures(listOf(shown)))

    @Test
    fun `a reply with only a picture is a reply, with its turn's actions`() {
        val reply = transcriptItems(listOf(question, pictureOnly)).filterIsInstance<ChatItem.Assistant>().single()
        assertEquals(listOf<ToolExtra>(shown), reply.pictures)
        assertTrue(reply.turn != null)
    }

    @Test
    fun `a picture before a tool step isn't turned into a line of narration`() {
        val step = msg("a1", Role.ASSISTANT, Part.Text("First a cat"), Part.ReplyPictures(listOf(shown)), Part.ToolCall("t1", "read_file", "{}"))
        val items = turnItems(listOf(step, msg("a2", Role.ASSISTANT, Part.Text("Done."))), emptyMap())
        assertEquals(listOf(listOf<ToolExtra>(shown), emptyList()), items.filterIsInstance<ChatItem.Assistant>().map { it.pictures })
    }

    @Test
    fun `without words, nothing that needs them is offered`() {
        val turn = TurnBranch("u1", Branch(0, listOf("u1")), last = true)
        host.show { AssistantText("", turn = turn, pictures = listOf(ToolExtra.PictureNotShown(NotShownReason.BROKEN))) }
        assertEquals(listOf("Regenerate", "Fork into new chat", "What was sent"), host.labels())
    }

    @Test
    fun `an export names the picture and says AI made it`() {
        val items = transcriptItems(listOf(question, pictureOnly))
        assertTrue(ChatExport.hasAiText(items))
        val md = ChatExport.markdown("Cat", 0, items, ZoneOffset.UTC)
        assertTrue("`image-1.png`" in md.substringAfter("**Locus:**"), md)
        // One that isn't shown leaves nothing to export.
        val refused = listOf(ChatItem.Assistant("a", "", pictures = listOf(ToolExtra.PictureNotShown(NotShownReason.BROKEN))))
        assertFalse(ChatExport.hasAiText(refused))
        assertFalse("Locus:" in ChatExport.markdown("Cat", 0, refused, ZoneOffset.UTC))
    }

    @Test
    fun `a page holds the picture in a part marked as AI's`() {
        fun page(image: (Part.Attachment) -> String?) =
            ChatPage.build("Cat", null, transcriptItems(listOf(question, pictureOnly)), PageLabels(), false, PublishPage.Scrubber(emptyList()), image)
        val page = page { "data:image/png;base64,Q0FU" }
        assertEquals(1, page.images)
        assertTrue(Regex("<div class=\"ai\"[^>]*><p><img src=\"data:image/png;base64,Q0FU\" alt=\"image-1.png\">").containsMatchIn(page.html), page.html)
        // None for the page (too large, or its copy is gone): named, as an export does, and no part marked as AI's without anything in it.
        val without = page { null }.html
        assertTrue("<p class=\"files\">Attached: image-1.png</p>" in without, without)
        assertFalse("class=\"ai\"" in without)
    }

    @Test
    fun `each shared copy has a folder of its own, so a later share never replaces one`() {
        val dir = Files.createTempDirectory("reply-share").toFile()
        val files = AttachmentFiles(Workspace(File(dir, "files/workspace"), File(dir, "trash")))
        fun kept(name: String, bytes: String): Part.Attachment {
            val file = File(dir, "files/connector-images/c/$name.png").apply { parentFile!!.mkdirs(); writeText(bytes) }
            return cat.copy(path = file.path, sizeBytes = file.length())
        }
        val first = copyPictures(files, listOf(kept("aaa", "first")), File(dir, "exports/c")).single()
        val second = copyPictures(files, listOf(kept("bbb", "second")), File(dir, "exports/c")).single()
        assertEquals(listOf("image-1.png", "image-1.png"), listOf(first.name, second.name))
        assertEquals(listOf("first", "second"), listOf(first.readText(), second.readText()))
        // The same picture again: its copy is as it was, and new for the hour's sweep.
        first.setLastModified(1_000)
        assertEquals(first, copyPictures(files, listOf(kept("aaa", "first")), File(dir, "exports/c")).single())
        assertTrue(first.lastModified() > 1_000)
        dir.deleteRecursively()
    }

    @Test
    fun `voice mode says that the reply is a picture`() {
        val words = VoiceWords()
        assertEquals(words.pictureReply, voiceView(Fx.state(transcriptItems(listOf(question, pictureOnly))), words).replyText)
        val both = msg("a", Role.ASSISTANT, Part.Text("A cat."), Part.ReplyPictures(listOf(shown)))
        assertEquals("A cat.", voiceView(Fx.state(transcriptItems(listOf(question, both))), words).replyText)
        val refused = msg("a", Role.ASSISTANT, Part.ReplyPictures(listOf(ToolExtra.PictureNotShown(NotShownReason.BROKEN))))
        assertEquals(words.pictureNotShown, voiceView(Fx.state(transcriptItems(listOf(question, refused))), words).replyText)
    }
}
