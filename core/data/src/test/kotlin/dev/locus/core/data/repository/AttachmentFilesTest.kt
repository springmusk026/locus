package dev.locus.core.data.repository

import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.ReadRace
import dev.locus.core.data.auth.ProviderCredentials
import dev.locus.core.llm.BearerSource
import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import java.util.Base64
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A chat's attachments go to the model provider read through the workspace (#597): a link a Linux program
 * put at an attachment's name in `inbox/`, or `inbox/` swapped for a link at the open, never sends Locus's
 * private data; the attachment goes as a note instead.
 */
class AttachmentFilesTest {
    private val tmp: File = Files.createTempDirectory("attachment-files").toFile().canonicalFile

    /** Locus's own folder holding the workspace (`files/`), which Linux can't name. */
    private val files = File(tmp, "files")
    private val workspace = Workspace(File(files, "workspace"), File(tmp, "trash"))
    private val inbox = File(workspace.base, "inbox").apply { mkdirs() }

    /** Stands for Locus's private data. */
    private val private = File(files, "databases").apply { mkdirs() }
    private val secretBytes = PNG + "SECRET-ROW".toByteArray()

    private val race = ReadRace()

    @After
    fun cleanup() {
        race.close()
        tmp.deleteRecursively()
    }

    private fun attachment(file: File) = Part.Attachment(file.name, "image/png", file.path, "inbox/${file.name}", file.length())

    /** The request body a provider gets for a user message with [attachment]. */
    private suspend fun sentFor(attachment: Part.Attachment): String {
        val bodies = mutableListOf<String>()
        val http = HttpClient(MockEngine { req ->
            bodies += (req.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
            respond("", HttpStatusCode.OK)
        })
        val credentials = ProviderCredentials(http, apiKey = { "k" }, bearer = { BearerSource { "t" } }, attachments = AttachmentFiles(workspace))
        val provider = ProviderConfig("o", "O", ApiFormat.OPENAI_CHAT, "https://x.test/v1", "m")
        val history = listOf(Message("u", "c", Role.USER, listOf(Part.Text("look"), attachment), 0))
        runCatching { credentials.chatModel(provider).stream(ChatRequest("sys", history, emptyList())).toList() }
        return bodies.last()
    }

    @Test
    fun `a model request never sends a file through a link at the name or a swapped inbox`() = runTest {
        File(private, "locus.db").writeBytes(secretBytes)
        File(private, "shot.png").writeBytes(secretBytes)
        val secret = Base64.getEncoder().encodeToString(secretBytes)
        val real = File(inbox, "shot.png").apply { writeBytes(PNG + "pixels".toByteArray()) }

        // Without a race the picture goes inline, read through the workspace.
        assertTrue(Base64.getEncoder().encodeToString(real.readBytes()) in sentFor(attachment(real)))

        // A link at the name, leading out of the workspace: a note, nothing read.
        val planted = File(inbox, "planted.png").also { Files.createSymbolicLink(it.toPath(), File(private, "locus.db").toPath()) }
        val linked = sentFor(attachment(planted))
        assertFalse(secret in linked, linked)
        assertTrue("[Attached file: inbox/planted.png" in linked, linked)

        // inbox/ swapped for a link to Locus's data exactly at the open.
        race.arm(inbox, private)
        val swapped = sentFor(attachment(real))
        assertTrue(race.raced, "the read didn't go through the checked opener")
        assertFalse(secret in swapped, swapped)
        assertTrue("[Attached file: inbox/shot.png" in swapped, swapped)
    }

    @Test
    fun `a coding agent's picture block is read the same way`() = runTest {
        File(private, "shot.png").writeBytes(secretBytes)
        val real = File(inbox, "shot.png").apply { writeBytes(PNG) }
        val reader = AttachmentFiles(workspace)
        assertEquals(PNG.toList(), reader.read(real, 100)?.toList())
        race.arm(inbox, private)
        assertNull(reader.read(real, 100))
        assertTrue(race.raced)
        // The throwing form says why.
        race.arm(inbox, private)
        val error = assertFailsWith<ToolException> { reader.readBytes(real, 100) }
        assertTrue("link" in error.message.orEmpty(), error.message)
        // Over the cap: nothing.
        assertNull(reader.read(real, 2))
    }

    @Test
    fun `the workspace folder itself replaced with a link is refused, not read as Locus's own storage`() {
        val real = File(inbox, "shot.png").apply { writeBytes(PNG) }
        File(private, "inbox").mkdirs()
        File(private, "inbox/shot.png").writeBytes(secretBytes)
        val reader = AttachmentFiles(workspace)
        val aside = File(files, "workspace.real")
        Files.move(workspace.base.toPath(), aside.toPath())
        Files.createSymbolicLink(workspace.base.toPath(), private.toPath())
        try {
            assertNull(reader.read(real, 1000))
            assertFailsWith<ToolException> { reader.readBytes(real, 1000) }
        } finally {
            Files.delete(workspace.base.toPath())
            Files.move(aside.toPath(), workspace.base.toPath())
        }
    }

    @Test
    fun `Linux's files are read anchored on files-linux, and nothing outside Locus's storage is read`() {
        val rootfs = File(files, "linux/alpine").apply { mkdirs() }
        val ok = File(rootfs, "root/pic.png").apply { parentFile.mkdirs(); writeBytes(PNG) }
        val reader = AttachmentFiles(workspace)
        assertEquals(PNG.toList(), reader.read(ok, 100)?.toList())
        // A folder inside the rootfs that is a link to Locus's data: refused, though the file's own name isn't a link.
        File(private, "pic.png").writeBytes(secretBytes)
        Files.createSymbolicLink(File(rootfs, "tmp").toPath(), private.toPath())
        assertNull(reader.read(File(rootfs, "tmp/pic.png"), 100))
        // Somewhere that isn't Locus's own storage at all.
        val elsewhere = Files.createTempDirectory("not-locus").toFile()
        try {
            val stray = File(elsewhere, "pic.png").apply { writeBytes(PNG) }
            assertNull(reader.read(stray, 100))
        } finally {
            elsewhere.deleteRecursively()
        }
        // Locus's own storage outside the workspace and Linux (a tool's picture) is read as before.
        val kept = File(tmp, "cache/tool-images/a.png").apply { parentFile.mkdirs(); writeBytes(PNG) }
        assertEquals(PNG.toList(), reader.read(kept, 100)?.toList())
    }

    @Test
    fun `the workspace reached under another name for Locus's folder is still the workspace`() {
        val real = File(inbox, "shot.png").apply { writeBytes(PNG) }
        // As /data/user/0 is /data/data: a link to Locus's folder, not one inside it.
        val alias = File(Files.createTempDirectory("alias").toFile(), "user0").also { Files.createSymbolicLink(it.toPath(), tmp.toPath()) }
        try {
            val named = File(alias, "files/workspace/inbox/shot.png")
            assertEquals(PNG.toList(), AttachmentFiles(workspace).read(named, 100)?.toList())
            race.arm(inbox, private)
            File(private, "shot.png").writeBytes(secretBytes)
            assertNull(AttachmentFiles(workspace).read(named, 100))
            assertTrue(race.raced, "read through the workspace's checks")
            assertEquals(PNG.toList(), real.readBytes().toList())
        } finally {
            alias.parentFile.deleteRecursively()
        }
    }

    @Test
    fun `saving a sent file's chip copies it checked, and a refusal removes the document`() {
        val real = File(inbox, "report.pdf").apply { writeText("%PDF ok") }
        File(private, "report.pdf").writeText("SECRET-ROW")
        val reader = AttachmentFiles(workspace)
        var discarded = 0
        val out = java.io.ByteArrayOutputStream()
        assertTrue(reader.saveOut(real, { out }) { discarded++ })
        assertEquals("%PDF ok", out.toString())
        race.arm(inbox, private)
        var opened = false
        assertFailsWith<ToolException> { reader.saveOut(real, { opened = true; java.io.ByteArrayOutputStream() }) { discarded++ } }
        assertTrue(race.raced)
        assertFalse(opened, "the document is never written")
        assertEquals(1, discarded)
    }

    private companion object {
        val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }
}
