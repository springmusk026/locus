package dev.locus.core.data.acp

import dev.locus.core.agent.tools.Workspace
import dev.locus.core.data.remote.RemoteEntry
import dev.locus.core.data.remote.RemoteFs
import dev.locus.core.data.remote.RemoteStat
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Attaching any file to a coding agent's message (docs/design/unified-agent-chats.md, "Attachments"): the block each
 * capability calls for, the copy's name and place, the size cap, credentials kept back, and the JSON per the ACP schema.
 */
class AgentAttachmentsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val none = AttachCaps(image = false, audio = false, embedded = false)
    private val all = AttachCaps(image = true, audio = true, embedded = true)
    private val day = LocalDate.of(2026, 12, 16)

    private fun file(name: String, mime: String, size: Long = 100, text: Boolean = false) = AttachFile(name, mime, size, text)

    @Test
    fun `each capability picks its block, and a link is the way for everything else`() {
        val png = file("shot.png", "image/png")
        val wav = file("note.wav", "audio/wav")
        val pdf = file("spec.pdf", "application/pdf")
        val log = file("build.log", "text/plain", text = true)
        // Pictures and recordings as themselves only when the agent says it takes them.
        assertEquals(AttachPlan.Image, AttachPlanner.plan(png, all, canCopy = true))
        assertEquals(AttachPlan.Link, AttachPlanner.plan(png, none, canCopy = true))
        assertEquals(AttachPlan.Audio, AttachPlanner.plan(wav, all, canCopy = true))
        assertEquals(AttachPlan.Link, AttachPlanner.plan(wav, none, canCopy = true))
        // Anything else is a copy the agent reads, whatever it advertises: every agent takes resource links.
        assertEquals(AttachPlan.Link, AttachPlanner.plan(pdf, none, canCopy = true))
        assertEquals(AttachPlan.Link, AttachPlanner.plan(log, all, canCopy = true))
        // No folder to copy into: small text inline when the agent takes embedded context, else refused.
        assertEquals(AttachPlan.Embed, AttachPlanner.plan(log, all, canCopy = false))
        assertEquals(AttachPlan.Refuse(AttachRefusal.NO_ROUTE), AttachPlanner.plan(log, none, canCopy = false))
        assertEquals(AttachPlan.Refuse(AttachRefusal.NO_ROUTE), AttachPlanner.plan(pdf, all, canCopy = false))
        assertEquals(AttachPlan.Refuse(AttachRefusal.NO_ROUTE), AttachPlanner.plan(log.copy(size = AgentAttachments.MAX_EMBED + 1), all, canCopy = false))
        // Too big, or a credential, never goes.
        assertEquals(AttachPlan.Refuse(AttachRefusal.TOO_BIG), AttachPlanner.plan(pdf.copy(size = AgentAttachments.MAX_BYTES + 1), all, canCopy = true))
        assertEquals(AttachPlan.Refuse(AttachRefusal.SECRET), AttachPlanner.plan(file(".env", "text/plain", text = true), all, canCopy = true))
        assertEquals(AttachPlan.Refuse(AttachRefusal.SECRET), AttachPlanner.plan(file("id_ed25519", "application/octet-stream"), all, canCopy = true))
    }

    @Test
    fun `a copy takes the first free name, in a dated folder`() {
        val taken = setOf("report.pdf", "report (2).pdf", "Makefile")
        assertEquals("notes.md", AttachPlanner.freeName("notes.md") { it in taken })
        assertEquals("report (3).pdf", AttachPlanner.freeName("report.pdf") { it in taken })
        assertEquals("Makefile (2)", AttachPlanner.freeName("Makefile") { it in taken })
        assertEquals("attachments/2026-12-16", AttachPlanner.folderFor(day))
        assertEquals("passwd", AgentAttachments.safeName("../../etc/passwd"))
        assertEquals("bashrc", AgentAttachments.safeName(".bashrc"))
    }

    private val workspace by lazy { Workspace(File(tmp.root, "workspace"), File(tmp.root, "trash")) }

    private fun attachments(fs: RemoteFs? = null, vault: Collection<String> = emptyList()) = AgentAttachments(
        workspace,
        remote = { _, block -> block(fs ?: error("no SSH here")) },
        vaultValues = { vault },
    )

    private fun picked(name: String, bytes: ByteArray, mime: String): AgentAttachments.Pending {
        val f = File(tmp.newFolder(), name).apply { writeBytes(bytes) }
        return AgentAttachments.Pending(name, f.path, mime, f.length())
    }

    @Test
    fun `on the phone the file is copied into the session's folder, beside an earlier one of the same name, and linked`() = runBlocking {
        val folder = File(workspace.base, "projects/garden-app/attachments/2026-12-16").apply { mkdirs() }
        File(folder, "spec.pdf").writeText("older")
        val where = ExternalWhere.Phone("projects/garden-app")
        val result = attachments().blocks(where, none, listOf(picked("spec.pdf", ByteArray(2048) { 1 }, "application/pdf")), day).single()
        val sent = assertIs<AttachResult.Sent>(result)
        assertEquals(2048, File(folder, "spec (2).pdf").length())
        assertEquals("older", File(folder, "spec.pdf").readText())
        assertEquals(
            json("""{"type":"resource_link","uri":"file:///workspace/projects/garden-app/attachments/2026-12-16/spec (2).pdf","name":"spec (2).pdf","mimeType":"application/pdf","size":2048}"""),
            sent.block.toJson(),
        )
        assertEquals("/workspace/projects/garden-app/attachments/2026-12-16/spec (2).pdf", sent.shown.path)
    }

    @Test
    fun `a picture goes as a picture to an agent that takes them, and a recording as audio`() = runBlocking {
        val where = ExternalWhere.Phone("projects/garden-app")
        val (shot, note) = attachments().blocks(where, all, listOf(picked("a.png", byteArrayOf(1, 2, 3), "image/png"), picked("n.wav", byteArrayOf(4, 5), "audio/wav")), day)
        assertEquals(json("""{"type":"image","data":"AQID","mimeType":"image/png"}"""), assertIs<AttachResult.Sent>(shot).block.toJson())
        assertEquals(json("""{"type":"audio","data":"BAU=","mimeType":"audio/wav"}"""), assertIs<AttachResult.Sent>(note).block.toJson())
        // Nothing was copied for them.
        assertTrue(!File(workspace.base, "projects/garden-app/attachments").exists())
    }

    @Test
    fun `over SSH the file is uploaded into the session's folder on the computer and linked there`() = runBlocking {
        val fs = FakeFs().apply { existing += "/home/sam/app/attachments/2026-12-16" to "build.log" }
        val where = ExternalWhere.Ssh("h1", "mac-mini", "/home/sam/app")
        val pick = picked("build.log", "ok\n".toByteArray(), "text/plain")
        val sent = assertIs<AttachResult.Sent>(attachments(fs).blocks(where, none, listOf(pick), day).single())
        assertEquals(listOf("/home/sam/app/attachments/2026-12-16/build (2).log"), fs.uploads)
        assertEquals("file:///home/sam/app/attachments/2026-12-16/build (2).log", (sent.block as AcpPromptBlock.Link).uri)
        // The bubble's chip opens Locus's own copy: the computer's isn't on the phone.
        assertEquals(pick.path, sent.shown.path)
    }

    @Test
    fun `when the computer refuses the upload, small text goes inline if the agent takes it, else the file is refused`() = runBlocking {
        val fs = FakeFs(failUploads = true)
        val where = ExternalWhere.Ssh("h1", "mac-mini", "/home/sam/app")
        val pick = picked("build.log", "FAILED: 2 tests\n".toByteArray(), "text/plain")
        val inline = assertIs<AttachResult.Sent>(attachments(fs).blocks(where, all, listOf(pick), day).single())
        assertEquals(json("""{"type":"resource","resource":{"uri":"file:///build.log","text":"FAILED: 2 tests\n","mimeType":"text/plain"}}"""), inline.block.toJson())
        assertEquals(AttachResult.Failed("build.log", AttachRefusal.NO_ROUTE), attachments(fs).blocks(where, none, listOf(pick), day).single())
        val zip = picked("site.zip", byteArrayOf(0, 1, 0, 2), "application/zip")
        assertEquals(AttachResult.Failed("site.zip", AttachRefusal.NO_ROUTE), attachments(fs).blocks(where, all, listOf(zip), day).single())
    }

    @Test
    fun `credentials and files over the cap are kept back with the reason`() = runBlocking {
        val where = ExternalWhere.Phone("projects/garden-app")
        val key = picked("deploy.pem", "-----BEGIN PRIVATE KEY-----".toByteArray(), "application/x-pem-file")
        val config = picked("config.yaml", "token: sk-live-0123456789abcdef\n".toByteArray(), "text/yaml")
        val big = File(tmp.newFolder(), "video.mp4").also { RandomAccessFile(it, "rw").use { f -> f.setLength(AgentAttachments.MAX_BYTES + 1) } }
        val results = attachments(vault = listOf("sk-live-0123456789abcdef")).blocks(
            where, all, listOf(key, config, AgentAttachments.Pending("video.mp4", big.path, "video/mp4", big.length())), day,
        )
        assertEquals(
            listOf(AttachResult.Failed("deploy.pem", AttachRefusal.SECRET), AttachResult.Failed("config.yaml", AttachRefusal.SECRET), AttachResult.Failed("video.mp4", AttachRefusal.TOO_BIG)),
            results,
        )
        assertTrue(!File(workspace.base, "projects/garden-app/attachments").exists())
    }

    @Test
    fun `the agent's audio capability is read from initialize`() {
        val info = AcpAgentInfo.parse(json("""{"protocolVersion":1,"agentCapabilities":{"promptCapabilities":{"image":true,"audio":true,"embeddedContext":false}}}"""))
        assertEquals(AttachCaps(image = true, audio = true, embedded = false), AttachCaps.of(info))
        assertEquals(AttachCaps(image = false, audio = false, embedded = false), AttachCaps.of(null))
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

    /** A computer's files: [existing] names by folder, uploads recorded; [failUploads] refuses every write. */
    private class FakeFs(private val failUploads: Boolean = false) : RemoteFs {
        val existing = mutableListOf<Pair<String, String>>()
        val uploads = mutableListOf<String>()

        override suspend fun list(dir: String) = existing.filter { it.first == dir }.map { RemoteEntry(it.second, RemoteEntry.Kind.FILE, RemoteStat(1, 1, false)) }
        override suspend fun stat(path: String): RemoteStat? = null
        override suspend fun upload(path: String, source: () -> InputStream, executable: Boolean): RemoteStat {
            if (failUploads) error("Permission denied")
            uploads += path
            return RemoteStat(source().use { it.readBytes() }.size.toLong(), 1, false)
        }
        override suspend fun download(path: String, sink: OutputStream, maxBytes: Long) = 0L
        override suspend fun readFrom(path: String, offset: Long, maxBytes: Int) = ByteArray(0)
        override suspend fun mkdirs(path: String) = Unit
        override suspend fun remove(path: String) = Unit
    }
}
