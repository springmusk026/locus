package dev.locus.core.llm

import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Attached files are read for each request through the [AttachmentReader] the model was built with (#597): the
 * app's reads the workspace through the workspace. Without one, a link a Linux program put at the attachment's
 * name is still refused, so a private file never goes to the provider; the attachment goes as a note.
 */
class AttachmentReadsTest {
    private val tmp: File = Files.createTempDirectory("attachment-reads").toFile().canonicalFile
    private val secret = File(tmp, "private/locus.db").apply { parentFile.mkdirs(); writeBytes(PNG + "SECRET-ROW".toByteArray()) }
    private val inbox = File(tmp, "workspace/inbox").apply { mkdirs() }
    private val real = File(inbox, "real.png").apply { writeBytes(PNG + "pixels".toByteArray()) }
    private val planted = File(inbox, "shot.png").also { Files.createSymbolicLink(it.toPath(), secret.toPath()) }

    private fun attachment(file: File, mime: String = "image/png") = Part.Attachment(file.name, mime, file.path, "inbox/${file.name}", file.length())

    private fun userWith(vararg a: Part.Attachment) = listOf(Message("u", "c", Role.USER, listOf(Part.Text("look")) + a, 0))

    private val secretBase64 = Base64.getEncoder().encodeToString(secret.readBytes())

    @AfterTest
    fun cleanup() {
        tmp.deleteRecursively()
    }

    @Test
    fun `a link at an attachment's name is never read, by any format, without a reader given`() {
        assertIs<AttachmentPayload.Note>(payload(attachment(planted), allowPdf = true, AttachmentReader.NoFollow))
        assertIs<AttachmentPayload.Note>(payload(attachment(planted, "application/pdf"), allowPdf = true, AttachmentReader.NoFollow))
        assertIs<AttachmentPayload.Image>(payload(attachment(real), allowPdf = true, AttachmentReader.NoFollow))
        val http = RecordingEngine(body = "").client
        val history = userWith(attachment(planted), attachment(real))
        val wires = listOf(
            AnthropicChatModel(http, ProviderConfig("a", "A", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "m"), "k").toWireMessages(history).toString(),
            OpenAiChatModel(http, ProviderConfig("o", "O", ApiFormat.OPENAI_CHAT, "https://x.test/v1", "m"), "k").toWireMessages(history).toString(),
            OpenAiResponsesModel(http, ProviderConfig("r", "R", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "m"), "k").toInputItems(history).toString(),
            GeminiContents.of(history).toString(),
        )
        val realBase64 = Base64.getEncoder().encodeToString(real.readBytes())
        wires.forEach { wire ->
            assertFalse(secretBase64 in wire, wire)
            assertTrue(realBase64 in wire, "the plain attachment still goes inline: $wire")
            assertTrue("[Attached file: inbox/shot.png" in wire, "the planted one goes as a note: $wire")
        }
    }

    @Test
    fun `every format reads attachments through the reader it was built with, capped at the inline limit`() {
        val asked = mutableListOf<Pair<String, Long>>()
        val reader = AttachmentReader { file, max -> asked += file.name to max; if (file == real) "checked".toByteArray() else null }
        val http = RecordingEngine(body = "").client
        val history = userWith(attachment(real), attachment(planted))
        val models = listOf(
            ProviderConfig("a", "A", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "m"),
            ProviderConfig("o", "O", ApiFormat.OPENAI_CHAT, "https://x.test/v1", "m"),
            ProviderConfig("r", "R", ApiFormat.OPENAI_RESPONSES, "https://api.openai.com/v1", "m"),
            ProviderConfig("g", "G", ApiFormat.GEMINI, "https://generativelanguage.googleapis.com/v1beta", "m"),
        ).map { assertIs<RecordingsChatModel>(ChatModels.create(http, it, "k", attachments = reader)).inner }
        val wires = models.map { model ->
            when (model) {
                is AnthropicChatModel -> model.toWireMessages(history).toString()
                is OpenAiChatModel -> model.toWireMessages(history).toString()
                is OpenAiResponsesModel -> model.toInputItems(history).toString()
                is GeminiChatModel -> model.buildBody(ChatRequest("", history, emptyList())).toString()
                else -> error("unexpected $model")
            }
        }
        wires.forEach { wire ->
            assertTrue(Base64.getEncoder().encodeToString("checked".toByteArray()) in wire, wire)
            assertFalse(secretBase64 in wire, wire)
            assertTrue("[Attached file: inbox/shot.png" in wire, wire)
        }
        assertEquals(List(4) { listOf("real.png" to MAX, "shot.png" to MAX) }.flatten(), asked)
        // A type that never goes inline isn't read at all.
        asked.clear()
        assertIs<AttachmentPayload.Note>(payload(attachment(real, "text/plain"), allowPdf = true, reader))
        assertTrue(asked.isEmpty())
    }

    private companion object {
        val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        const val MAX = 5L * 1024 * 1024
    }
}
